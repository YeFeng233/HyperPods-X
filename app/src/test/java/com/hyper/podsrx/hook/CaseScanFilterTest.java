package com.hyper.podsrx.hook;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class CaseScanFilterTest {
    @Test public void matchesStandaloneAndPrefixedCaseReports() throws ReflectiveOperationException {
        byte[] standalone = new byte[19];
        standalone[0] = 0x07;
        standalone[1] = 0x11;
        byte[] prefixed = new byte[23];
        prefixed[0] = 0x12;
        prefixed[1] = 0x02;
        prefixed[2] = 0x11;
        prefixed[3] = 0x22;
        System.arraycopy(standalone, 0, prefixed, 4, standalone.length);

        assertTrue(matches(standalone));
        assertTrue(matches(prefixed));
        assertFalse(matches(Arrays.copyOf(prefixed, prefixed.length - 1)));
    }

    private static boolean matches(byte[] manufacturerData) throws ReflectiveOperationException {
        byte[] advertisement = new byte[manufacturerData.length + 4];
        advertisement[0] = (byte) (manufacturerData.length + 3);
        advertisement[1] = (byte) 0xff;
        advertisement[2] = 0x4c;
        System.arraycopy(manufacturerData, 0, advertisement, 4, manufacturerData.length);
        ScanRecord record = (ScanRecord) ScanRecord.class.getMethod("parseFromBytes", byte[].class)
            .invoke(null, (Object) advertisement);
        ScanResult result = new ScanResult(null, record, -50, 1);
        return ScanEngine.caseFilters().stream().anyMatch(filter -> filter.matches(result));
    }
}
