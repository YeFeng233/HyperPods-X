#include <jni.h>

#include "aeld_codec.h"
#include "port_api.h"

void port_codecs(const port::CodecPlugin* const** codecs, size_t* count) {
    static const port::CodecPlugin* plugins[] = {aeld::plugin()};
    *codecs = plugins;
    *count = 1;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hyper_podsrx_hook_BluetoothAudioNative_installed(JNIEnv*, jclass) {
    return port::installed();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hyper_podsrx_hook_BluetoothAudioNative_status(JNIEnv*, jclass) {
    return (aeld::encoder_ready() ? 1 : 0) |
        (port::spatial().ready() ? 2 : 0) |
        (port::spatial().rendering() ? 4 : 0) |
        (port::spatial().tracking() ? 8 : 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyper_podsrx_hook_BluetoothAudioNative_setTarget(JNIEnv*, jclass, jlong address) {
    port::set_target(static_cast<uint64_t>(address));
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyper_podsrx_hook_BluetoothAudioNative_setEnabled(JNIEnv*, jclass, jboolean enabled) {
    port::spatial().set_enabled(enabled);
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyper_podsrx_hook_BluetoothAudioNative_setPose(JNIEnv*, jclass, jfloat x, jfloat y,
                                                        jfloat z, jlong captured) {
    port::spatial().set_pose({x, y, z}, captured);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hyper_podsrx_hook_BluetoothAudioNative_vendorSpoofInstalled(JNIEnv*, jclass) {
    return port::vendor_spoof_installed();
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyper_podsrx_hook_BluetoothAudioNative_setVendorSpoofEnabled(JNIEnv*, jclass,
                                                                      jboolean enabled) {
    port::set_vendor_spoof_enabled(enabled);
}
