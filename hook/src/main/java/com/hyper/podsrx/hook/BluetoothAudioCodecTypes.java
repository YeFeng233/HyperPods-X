package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothCodecType;
import android.os.Parcel;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;

/** Framework representation of the vendor AAC-ELD codec and its software PCM path. */
final class BluetoothAudioCodecTypes {
    static final int INDEX = 17;
    static final long CODEC_ID = 0x0000008001004cffL;

    private BluetoothAudioCodecTypes() {}

    static boolean isAacEld(BluetoothCodecConfig config) {
        BluetoothCodecType type = config == null ? null : config.getExtendedCodecType();
        return type != null && type.getCodecId() == CODEC_ID;
    }

    static void installType(XposedInterface module) throws ReflectiveOperationException {
        BluetoothCodecType type;
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeInt(INDEX);
            parcel.writeLong(CODEC_ID);
            parcel.writeString("AAC-ELD");
            parcel.setDataPosition(0);
            type = BluetoothCodecType.CREATOR.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
        module.hook(BluetoothCodecType.class.getDeclaredMethod("createFromType", int.class))
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> {
                if (ReloadLifecycle.isActive() && ((int) chain.getArg(0)) == INDEX) return type;
                return chain.proceed();
            });
    }

    static void installSoftwareFormat(XposedInterface module) throws ReflectiveOperationException {
        Field encoderFormat = BluetoothCodecConfig.class.getDeclaredField("mEncoderFormat");
        encoderFormat.setAccessible(true);
        module.hook(BluetoothCodecStatus.class.getDeclaredMethod("writeToParcel", Parcel.class, int.class))
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> {
                BluetoothCodecConfig config = ((BluetoothCodecStatus) chain.getThisObject()).getCodecConfig();
                if (!isAacEld(config)) return chain.proceed();
                synchronized (config) {
                    int previous = encoderFormat.getInt(config);
                    encoderFormat.setInt(config, 0x7f000000); // AUDIO_FORMAT_DEFAULT software encoding on HyperOS.
                    try {
                        return chain.proceed();
                    } finally {
                        encoderFormat.setInt(config, previous);
                    }
                }
            });
    }
}
