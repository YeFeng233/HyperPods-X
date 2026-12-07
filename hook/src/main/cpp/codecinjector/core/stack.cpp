// Bluetooth stack adapter: resolves the stack by symbol name when libbluetooth_jni.so loads, adds
// the registered vendor codecs to A2DP codec initialization and vendor dispatch, and restarts the
// audio HAL software session when a codec's PCM rate changes.

#include "port_api.h"

#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <stdint.h>
#include <string.h>
#include <sys/system_properties.h>
#include <unistd.h>
#include <atomic>

#include "elf_symbols.h"
#include "registration.h"
#include "vendor_dispatch.h"

namespace port {
namespace {
using Hook = int (*)(void*, void*, void**);
using Unhook = int (*)(void*);
using Init = bool (*)(void*);
using Supports = bool (*)(int32_t);
using Construct = void (*)(void*, int32_t, bool);
using BaseConstruct = void (*)(void*, int32_t, uint64_t, const void*, int32_t);
using BaseDestroy = void (*)(void*);
using SizedDelete = void (*)(void*, size_t);
using IsSupported = bool (*)(void*, int32_t);
constexpr char kImage[] = "/apex/com.android.bt/lib64/libbluetooth_jni.so";
Hook hook;
Unhook unhook;
void* init_backup;
void* supports_backup;
void* construct_backup;
void* vendor_index_backup;
void* vendor_valid_backup;
void* vendor_init_backup;
void* vendor_encoder_backup;
void* header_backup;
void* timestamp_backup;
void* get_config_backup;
void* set_config_backup;
void* user_config_backup;
BaseConstruct base_construct;
BaseDestroy base_destroy;
SizedDelete sized_delete;
IsSupported is_supported;
unsigned int supports_logs;
unsigned int factory_answer_logs;
unsigned int vendor_logs;
DolbyHalStage stage;
std::atomic<bool> installed_hooks{false};
std::atomic<uint64_t> target_address{0};
thread_local bool peer_allows_eld = false;

class PeerSelection {
public:
    explicit PeerSelection(const uint8_t* address) : previous_(peer_allows_eld) {
        uint64_t value = 0;
        for (size_t i = 0; i < 6; ++i) value = (value << 8) | address[i];
        peer_allows_eld = value && value == target_address.load(std::memory_order_acquire);
    }
    ~PeerSelection() { peer_allows_eld = previous_; }

private:
    const bool previous_;
};

uint8_t get_config(uint8_t handle, const uint8_t* address, uint8_t* codec,
                   uint8_t* sep, uint8_t seid, uint8_t* protection_count, uint8_t* protection) {
    using Original = uint8_t (*)(uint8_t, const uint8_t*, uint8_t*, uint8_t*, uint8_t, uint8_t*, uint8_t*);
    PeerSelection peer(address);
    return reinterpret_cast<Original>(get_config_backup)(
        handle, address, codec, sep, seid, protection_count, protection);
}

void set_config(uint8_t handle, const uint8_t* address, const uint8_t* codec, uint8_t seid,
                uint8_t protection_count, const uint8_t* protection, uint8_t local_sep, uint8_t avdt) {
    using Original = void (*)(uint8_t, const uint8_t*, const uint8_t*, uint8_t,
                              uint8_t, const uint8_t*, uint8_t, uint8_t);
    PeerSelection peer(address);
    reinterpret_cast<Original>(set_config_backup)(
        handle, address, codec, seid, protection_count, protection, local_sep, avdt);
}

bool set_user_config(void* state, const uint8_t* address, const void* config, bool* restart) {
    using Original = bool (*)(void*, const uint8_t*, const void*, bool*);
    PeerSelection peer(address);
    return reinterpret_cast<Original>(user_config_backup)(state, address, config, restart);
}

bool logs_left(unsigned int* counter) {
    return __atomic_fetch_add(counter, 1U, __ATOMIC_RELAXED) < 32U;
}

bool original_init(void* codecs) { return reinterpret_cast<Init>(init_backup)(codecs); }
bool original_supports(int32_t index) {
    bool result = reinterpret_cast<Supports>(supports_backup)(index);
    if (codec_for_index(index) && logs_left(&supports_logs)) info("provider_supports", result, index);
    return result;
}
void original_construct(void* object, int32_t index, bool source) {
    reinterpret_cast<Construct>(construct_backup)(object, index, source);
}
void construct_base(void* object, const CodecPlugin& codec) {
    // libc++ short string holding the codec name.
    struct ShortString { uint8_t bytes[24]; } name{};
    const size_t length = strnlen(codec.name, sizeof(name.bytes) - 2);
    name.bytes[0] = static_cast<uint8_t>(length * 2);
    memcpy(name.bytes + 1, codec.name, length);
    memset(object, 0, kCodecObjectSize);
    base_construct(object, codec.index, codec.codec_id, &name, codec.priority);
    info("codec_constructed", codec.index, 0);
}
void destroy_base(void* object) { base_destroy(object); }
void free_object(void* object, size_t size) { sized_delete(object, size); }

// Audio HAL software session restart on a PCM rate change. When the stack reconfigures the active
// stream it does not end the HAL session: setup_codec only sends the new PCM config as an update,
// which this audio HAL drops for A2DP software sessions ("ReportAudioConfigChanged invalid
// non-a2dpConfig type"), so the reopened output keeps the old rate (96 kHz PCM into a 48 kHz encoder
// sounds an octave low, the reverse plays fast). A session started afresh carries the right config,
// so after setup_codec the session is ended and started again when the rate changed.
using SessionCall = void (*)();
using SetupCodec = bool (*)(const void*);
void* setup_codec_backup;
void* start_session_backup;
void* end_session_backup;
uint32_t encoder_rate;       // rate reported by the last codec encoder init
bool encoder_rate_pending;   // that init precedes the next setup_codec
uint32_t configured_rate;    // rate of the last setup_codec, 0 when not a registered codec
uint32_t session_rate;       // rate the running HAL session was started with, 0 when unknown
bool session_started;

void observe_start_session() {
    reinterpret_cast<SessionCall>(start_session_backup)();
    session_started = true;
    session_rate = configured_rate;
}
void observe_end_session() {
    reinterpret_cast<SessionCall>(end_session_backup)();
    session_started = false;
    session_rate = 0;
}
bool observe_setup_codec(const void* config) {
    bool result = reinterpret_cast<SetupCodec>(setup_codec_backup)(config);
    configured_rate = encoder_rate_pending ? encoder_rate : 0;
    encoder_rate_pending = false;
    if (session_started && session_rate && configured_rate && session_rate != configured_rate) {
        info("session_restart", static_cast<int>(session_rate), static_cast<int>(configured_rate));
        observe_end_session();
        observe_start_session();
    }
    return result;
}

int32_t system_index(const uint8_t* codec) {
    return reinterpret_cast<int32_t (*)(const uint8_t*)>(vendor_index_backup)(codec);
}
bool system_valid(const uint8_t* codec) {
    return reinterpret_cast<bool (*)(const uint8_t*)>(vendor_valid_backup)(codec);
}
bool system_init_capability(int32_t index, void* capability) {
    return reinterpret_cast<bool (*)(int32_t, void*)>(vendor_init_backup)(index, capability);
}
const EncoderInterface* system_encoder(const uint8_t* codec) {
    return reinterpret_cast<const EncoderInterface* (*)(const uint8_t*)>(vendor_encoder_backup)(codec);
}
bool system_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    return reinterpret_cast<bool (*)(const uint8_t*, BtHdr*, uint16_t)>(header_backup)(codec, packet, frames);
}
bool system_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    return reinterpret_cast<bool (*)(const uint8_t*, const uint8_t*, uint32_t*)>(timestamp_backup)(codec, data, timestamp);
}
VendorDispatch dispatch({system_index, system_valid, system_init_capability,
                         system_encoder, system_header, system_timestamp});
int32_t route_index(const uint8_t* codec) {
    int32_t result = dispatch.source_index(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_source_index", result, 0);
    return result;
}
bool route_valid(const uint8_t* codec) {
    bool result = dispatch.source_valid(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_valid", result, codec[9]);
    return result;
}
bool route_init_capability(int32_t index, void* capability) {
    bool result = dispatch.init_capability(index, capability);
    if (codec_for_index(index) && logs_left(&vendor_logs)) info("vendor_sep_capability", result, index);
    return result;
}
const EncoderInterface* route_encoder(const uint8_t* codec) {
    const EncoderInterface* result = dispatch.encoder(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_encoder_interface", result != nullptr, 0);
    return result;
}
bool route_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    return dispatch.build_header(codec, packet, frames);
}
bool route_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    return dispatch.packet_timestamp(codec, data, timestamp);
}

bool observe_init(void* codecs) {
    info("codec_init_begin", 0, 0);
    bool result = initialize_registration(codecs);
    info("codec_init_end", result, 0);
    if (result) {
        for (size_t i = 0; i < codec_count(); ++i) {
            info("codec_enabled", is_supported(codecs, codec_at(i)->index), codec_at(i)->index);
        }
    }
    return result;
}
bool observe_supports(int32_t index) {
    bool result = registration_supports(index);
    if (codec_for_index(index) && logs_left(&factory_answer_logs)) info("factory_answer", result, index);
    return result;
}
void observe_construct(void* object, int32_t index, bool source) {
    registration_construct(object, index, source);
}

struct Image {
    bool found;
    uintptr_t base;
    bool supported_abi;
};

bool known_bluetooth_abi(const dl_phdr_info& image) {
    // These private codec object and vtable layouts were verified on this Bluetooth APEX.
    // Vendor builds can keep the same symbols while changing the objects behind them.
    constexpr uint8_t verified[] = {
        0xd4, 0x90, 0x07, 0x5e, 0xe8, 0x5a, 0x30, 0x56,
        0x47, 0xd1, 0xf6, 0xac, 0xf7, 0x0d, 0x7e, 0x40,
    };
    for (size_t i = 0; i < image.dlpi_phnum; ++i) {
        const auto& segment = image.dlpi_phdr[i];
        if (segment.p_type != PT_NOTE) continue;
        const auto* bytes = reinterpret_cast<const uint8_t*>(image.dlpi_addr + segment.p_vaddr);
        size_t remaining = segment.p_filesz;
        while (remaining >= sizeof(Elf64_Nhdr)) {
            Elf64_Nhdr note{};
            memcpy(&note, bytes, sizeof(note));
            bytes += sizeof(note);
            remaining -= sizeof(note);
            const size_t name_size = (static_cast<size_t>(note.n_namesz) + 3) & ~size_t{3};
            const size_t description_size = (static_cast<size_t>(note.n_descsz) + 3) & ~size_t{3};
            if (name_size > remaining || description_size > remaining - name_size) break;
            if (note.n_type == NT_GNU_BUILD_ID && note.n_namesz == 4 &&
                    note.n_descsz == sizeof(verified) && memcmp(bytes, "GNU", 4) == 0 &&
                    memcmp(bytes + name_size, verified, sizeof(verified)) == 0) return true;
            bytes += name_size + description_size;
            remaining -= name_size + description_size;
        }
    }
    return false;
}

int find_image(dl_phdr_info* entry, size_t, void* context) {
    if (!entry->dlpi_name || strcmp(entry->dlpi_name, kImage) != 0) return 0;
    auto* image = static_cast<Image*>(context);
    image->found = true;
    image->base = entry->dlpi_addr;
    image->supported_abi = known_bluetooth_abi(*entry);
    return 1;
}
bool target_process() {
    char cmdline[64]{};
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t count = read(fd, cmdline, sizeof(cmdline) - 1);
    close(fd);
    if (count <= 0 || strcmp(cmdline, "com.android.bluetooth") != 0) return false;
    char version[PROP_VALUE_MAX]{};
    __system_property_get("ro.mi.os.version.code", version);
    if (strcmp(version, "4") != 0) return false;
    __system_property_get("ro.build.version.sdk", version);
    return strcmp(version, "37") == 0;
}

// Optional SDP Device Identification (DID) vendor ID spoofing (0x004C / Apple Inc., Bluetooth SIG)
// to unlock AirPods multipoint / Smart Routing on Android. Only the first two uint16_t fields
// (vendor, vendor_id_source) of tSDP_DI_RECORD are touched so trailing array sizes stay opaque.
struct SdpDiRecordHeader {
    uint16_t vendor;
    uint16_t vendor_id_source;
};
using SetLocalDiRecord = uint8_t (*)(SdpDiRecordHeader*, uint32_t*);
void* di_record_backup;
std::atomic<bool> vendor_spoof_enabled{false};
std::atomic<bool> vendor_spoof_hooked{false};

uint8_t observe_set_local_di_record(SdpDiRecordHeader* record, uint32_t* handle) {
    auto original = reinterpret_cast<SetLocalDiRecord>(di_record_backup);
    if (!original) return 1;  // BTA_FAILURE
    if (record && vendor_spoof_enabled.load(std::memory_order_acquire)) {
        const uint16_t original_vendor = record->vendor;
        record->vendor = 0x004C;            // Apple Inc.
        record->vendor_id_source = 0x0001;  // Bluetooth SIG
        info("vendor_di_spoofed", static_cast<int>(original_vendor), 0x004C);
    }
    return original(record, handle);
}

void install_vendor_spoof(uintptr_t base) {
    void* target = resolve_symbol_containing(kImage, base, "BTA_DmSetLocalDiRecord");
    if (!target) {
        info("vendor_di_unavailable", 0, 0);
        return;
    }
    if (hook(target, reinterpret_cast<void*>(&observe_set_local_di_record), &di_record_backup) != 0 ||
        !di_record_backup) {
        info("vendor_di_hook_failed", 0, 0);
        return;
    }
    vendor_spoof_hooked.store(true, std::memory_order_release);
    info("vendor_di_installed", 1, vendor_spoof_enabled.load(std::memory_order_acquire) ? 1 : 0);
}

// Optional: without these symbols the codecs still work, only a rate change needs a reconnect.
void install_session_restart(uintptr_t base) {
    void* setup_target = nullptr;
    void* start_target = nullptr;
    void* end_target = nullptr;
    SymbolQuery queries[] = {
        {"_ZN9bluetooth5audio4a2dp11setup_codecERKNS1_24ahal_codec_configurationE", &setup_target},
        {"_ZN9bluetooth5audio4a2dp13start_sessionEv", &start_target},
        {"_ZN9bluetooth5audio4a2dp11end_sessionEv", &end_target},
    };
    constexpr size_t kCount = sizeof(queries) / sizeof(queries[0]);
    if (resolve_symbols(kImage, base, queries, kCount) != kCount) {
        info("session_restart_unavailable", 0, 0);
        return;
    }
    void* targets[] = {start_target, end_target, setup_target};
    void* replacements[] = {reinterpret_cast<void*>(&observe_start_session),
                            reinterpret_cast<void*>(&observe_end_session),
                            reinterpret_cast<void*>(&observe_setup_codec)};
    void** backups[] = {&start_session_backup, &end_session_backup, &setup_codec_backup};
    for (size_t i = 0; i < kCount; ++i) {
        if (hook(targets[i], replacements[i], backups[i]) != 0 || !*backups[i]) {
            for (size_t j = 0; j < i; ++j) unhook(targets[j]);
            info("session_restart_hook_failed", static_cast<int>(i), 0);
            return;
        }
    }
    info("session_restart_installed", 3, 0);
}

// Keeps the codecs whose encoder could be loaded.
size_t bind_codecs(const StackApi& stack) {
    const CodecPlugin* const* list = nullptr;
    size_t count = 0;
    port_codecs(&list, &count);
    const CodecPlugin* usable[kMaxCodecs];
    size_t kept = 0;
    for (size_t i = 0; i < count && kept < kMaxCodecs; ++i) {
        const bool bound = list[i]->bind(stack);
        info("codec_bound", bound, list[i]->index);
        if (bound) usable[kept++] = list[i];
    }
    set_codecs(usable, kept);
    return kept;
}

// Resolves and hooks the Bluetooth JNI image once; runs synchronously when the image is loaded, so
// the hooks are in place before JNI_OnLoad and the stack's codec initialization.
void install() {
    static bool attempted;
    if (attempted) return;
    Image image{};
    dl_iterate_phdr(find_image, &image);
    if (!image.found) return;
    attempted = true;
    install_vendor_spoof(image.base);
    if (!image.supported_abi) {
        info("unsupported_bluetooth_abi", 0, 0);
        return;
    }
    void* init_target = nullptr;
    void* supports_target = nullptr;
    void* construct_target = nullptr;
    void* vendor_index_target = nullptr;
    void* vendor_valid_target = nullptr;
    void* vendor_init_target = nullptr;
    void* vendor_encoder_target = nullptr;
    void* header_target = nullptr;
    void* timestamp_target = nullptr;
    void* base_construct_target = nullptr;
    void* base_destroy_target = nullptr;
    void* sized_delete_target = nullptr;
    void* is_supported_target = nullptr;
    void* allocate_target = nullptr;
    void* get_config_target = nullptr;
    void* set_config_target = nullptr;
    void* user_config_target = nullptr;
    SymbolQuery queries[] = {
        {"_ZN10A2dpCodecs4initEv", &init_target},
        {"_ZN9bluetooth5audio4a2dp8provider14supports_codecE23btav_a2dp_codec_index_t",
         &supports_target},
        {"_ZN18A2dpCodecConfigExtC1E23btav_a2dp_codec_index_tb", &construct_target},
        {"_Z27A2DP_VendorSourceCodecIndexPKh", &vendor_index_target},
        {"_Z29A2DP_IsVendorSourceCodecValidPKh", &vendor_valid_target},
        {"_Z26A2DP_VendorInitCodecConfig23btav_a2dp_codec_index_tP14AvdtpSepConfig",
         &vendor_init_target},
        {"_Z30A2DP_VendorGetEncoderInterfacePKh", &vendor_encoder_target},
        {"_Z21A2DP_BuildCodecHeaderPKhP6BT_HDRt", &header_target},
        {"_Z23A2DP_GetPacketTimestampPKhS0_Pj", &timestamp_target},
        {"_ZN15A2dpCodecConfigC2E23btav_a2dp_codec_index_tN9bluetooth4a2dp7CodecIdERKNSt3__1"
         "12basic_stringIcNS4_11char_traitsIcEENS4_9allocatorIcEEEE26btav_a2dp_codec_priority_t",
         &base_construct_target},
        {"_ZN15A2dpCodecConfigD2Ev", &base_destroy_target},
        {"_ZdlPvm", &sized_delete_target},
        {"_ZN10A2dpCodecs16isSupportedCodecE23btav_a2dp_codec_index_t", &is_supported_target},
        {"_Z10osi_mallocm", &allocate_target},
        {"_Z25bta_av_co_audio_getconfighRK10RawAddressPhS2_hS2_S2_", &get_config_target},
        {"_Z25bta_av_co_audio_setconfighRK10RawAddressPKhhhS3_hh", &set_config_target},
        {"_ZN7BtaAvCo18SetCodecUserConfigERK10RawAddressRK24btav_a2dp_codec_config_tPb",
         &user_config_target},
    };
    constexpr size_t kQueries = sizeof(queries) / sizeof(queries[0]);
    size_t resolved = resolve_symbols(kImage, image.base, queries, kQueries);
    for (size_t i = 0; i < kQueries; ++i)
        if (!*queries[i].address) info("symbol_missing", static_cast<int>(i), 0);
    if (resolved != kQueries) return;
    if (bind_codecs({reinterpret_cast<Allocate>(allocate_target), kImage, image.base}) == 0) {
        info("no_codecs", 0, 0);
        return;
    }
    base_construct = reinterpret_cast<BaseConstruct>(base_construct_target);
    base_destroy = reinterpret_cast<BaseDestroy>(base_destroy_target);
    sized_delete = reinterpret_cast<SizedDelete>(sized_delete_target);
    is_supported = reinterpret_cast<IsSupported>(is_supported_target);
    bind_registration({{original_init, original_supports, original_construct, construct_base},
                       destroy_base, free_object});
    void* targets[] = {supports_target,      construct_target,      vendor_index_target,
                       vendor_valid_target,  vendor_init_target,    vendor_encoder_target,
                       header_target,        timestamp_target,      get_config_target,
                       set_config_target,    user_config_target,    init_target};
    void* replacements[] = {reinterpret_cast<void*>(&observe_supports),
                            reinterpret_cast<void*>(&observe_construct),
                            reinterpret_cast<void*>(&route_index),
                            reinterpret_cast<void*>(&route_valid),
                            reinterpret_cast<void*>(&route_init_capability),
                            reinterpret_cast<void*>(&route_encoder),
                            reinterpret_cast<void*>(&route_header),
                            reinterpret_cast<void*>(&route_timestamp),
                            reinterpret_cast<void*>(&get_config),
                            reinterpret_cast<void*>(&set_config),
                            reinterpret_cast<void*>(&set_user_config),
                            reinterpret_cast<void*>(&observe_init)};
    void** backups[] = {&supports_backup, &construct_backup, &vendor_index_backup,
                        &vendor_valid_backup, &vendor_init_backup, &vendor_encoder_backup,
                        &header_backup, &timestamp_backup, &get_config_backup,
                        &set_config_backup, &user_config_backup, &init_backup};
    constexpr int count = sizeof(targets) / sizeof(targets[0]);
    for (int i = 0; i < count; ++i) {
        int result = hook(targets[i], replacements[i], backups[i]);
        if (result != 0 || !*backups[i]) {
            if (result == 0) unhook(targets[i]);
            for (int j = i - 1; j >= 0; --j) unhook(targets[j]);
            info("hook_failed", i, 0);
            return;
        }
    }
    info("installed", count, static_cast<int>(codec_count()));
    installed_hooks.store(true, std::memory_order_release);
    install_session_restart(image.base);
}
void library_loaded(const char* name, void*) {
    if (!name) return;
    size_t length = strlen(name), suffix = sizeof("libbluetooth_jni.so") - 1;
    if (length >= suffix && strcmp(name + length - suffix, "libbluetooth_jni.so") == 0) install();
}
}  // namespace

void info(const char* event, int a, int b) {
    __android_log_print(ANDROID_LOG_WARN, "HyperPods-Audio", "stage=module event=%s pid=%d a=%d b=%d",
                        event, getpid(), a, b);
}

bool installed() { return installed_hooks.load(std::memory_order_acquire); }

bool vendor_spoof_installed() { return vendor_spoof_hooked.load(std::memory_order_acquire); }

void set_vendor_spoof_enabled(bool enabled) {
    bool previous = vendor_spoof_enabled.exchange(enabled, std::memory_order_acq_rel);
    if (previous != enabled) {
        info("vendor_di_toggle", enabled ? 1 : 0, vendor_spoof_hooked.load(std::memory_order_acquire) ? 1 : 0);
    }
}

bool selection_allowed() { return peer_allows_eld; }

void set_target(uint64_t address) {
    target_address.store(address, std::memory_order_release);
}

DolbyHalStage& spatial() { return stage; }

void note_encoder_rate(uint32_t rate) {
    encoder_rate = rate;
    encoder_rate_pending = true;
}

}  // namespace port

using NativeOnModuleLoaded = void (*)(const char*, void*);
struct NativeAPIEntries {
    uint32_t version;
    port::Hook hook_func;
    port::Unhook unhook_func;
};
extern "C" __attribute__((visibility("default"), used))
NativeOnModuleLoaded native_init(const NativeAPIEntries* api) {
    if (!port::target_process() || !api || !api->hook_func || !api->unhook_func) return nullptr;
    port::hook = api->hook_func;
    port::unhook = api->unhook_func;
    port::install();  // the image may already be loaded; otherwise library_loaded() installs it
    return port::library_loaded;
}
