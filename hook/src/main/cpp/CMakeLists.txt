cmake_minimum_required(VERSION 3.22)
project(hyperpods_audio LANGUAGES C CXX)

set(PORT "${CMAKE_CURRENT_SOURCE_DIR}/codecinjector")
set(XZ "${PORT}/third_party/xz-embedded")
set(AIDL "${PORT}/third_party/aosp-effect-aidl-ndk")

add_library(xz_embedded STATIC
    "${XZ}/linux/lib/xz/xz_crc32.c"
    "${XZ}/linux/lib/xz/xz_crc64.c"
    "${XZ}/linux/lib/xz/xz_dec_stream.c"
    "${XZ}/linux/lib/xz/xz_dec_lzma2.c")
target_include_directories(xz_embedded PUBLIC "${XZ}/linux/include/linux" "${XZ}/userspace")
target_compile_definitions(xz_embedded PUBLIC XZ_USE_CRC64 XZ_DEC_ANY_CHECK)
set_target_properties(xz_embedded PROPERTIES POSITION_INDEPENDENT_CODE ON C_VISIBILITY_PRESET hidden)

file(GLOB_RECURSE AIDL_SOURCES CONFIGURE_DEPENDS "${AIDL}/src/*.cpp")
add_library(effect_aidl_ndk STATIC ${AIDL_SOURCES})
target_include_directories(effect_aidl_ndk SYSTEM PUBLIC "${AIDL}/include" "${AIDL}/binder_ndk_cpp")
target_compile_features(effect_aidl_ndk PUBLIC cxx_std_20)
set_target_properties(effect_aidl_ndk PROPERTIES POSITION_INDEPENDENT_CODE ON CXX_VISIBILITY_PRESET hidden)

add_library(hyperpods_audio SHARED
    bluetooth_audio.cpp
    "${PORT}/core/codec_registry.cpp"
    "${PORT}/core/dolby_hal_stage.cpp"
    "${PORT}/core/elf_symbols.cpp"
    "${PORT}/core/factory.cpp"
    "${PORT}/core/registration.cpp"
    "${PORT}/core/stack.cpp"
    "${PORT}/core/vendor_dispatch.cpp"
    "${PORT}/aeld/aeld_codec.cpp"
    "${PORT}/aeld/aeld_codec_info.cpp"
    "${PORT}/aeld/aeld_codec_state.cpp"
    "${PORT}/aeld/aeld_fdk.cpp"
    "${PORT}/aeld/aeld_packet.cpp"
    "${PORT}/aeld/aeld_source.cpp")
target_include_directories(hyperpods_audio PRIVATE "${PORT}/core" "${PORT}/aeld")
target_compile_features(hyperpods_audio PRIVATE cxx_std_20)
target_compile_options(hyperpods_audio PRIVATE -Wall -Wextra -Werror -fno-exceptions -fno-rtti
    -fvisibility=hidden -fvisibility-inlines-hidden)
target_link_options(hyperpods_audio PRIVATE "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
    "-Wl,-z,max-page-size=16384")
target_link_libraries(hyperpods_audio PRIVATE effect_aidl_ndk xz_embedded binder_ndk log dl)
