package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DeviceNameTest {

    private static DeviceName.Info of(String ua) {
        return DeviceName.of(ua, null);
    }

    private static DeviceName.Info info(String model, String os) {
        return new DeviceName.Info(model, os);
    }

    @Test
    void androidNamesItsModelAndVersion() {
        assertEquals(info("SM-S918N", "Android 14"),
                of("Mozilla/5.0 (Linux; Android 14; SM-S918N Build/UP1A.231005.007; wv) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"));
        // An app's default User-Agent.
        assertEquals(info("SM-S918N", "Android 14"), of("Dalvik/2.1.0 (Linux; U; Android 14; SM-S918N Build/UP1A.231005.007)"));
        assertEquals(info("SHW-M250S", "Android 4.0.4"), of("Mozilla/5.0 (Linux; U; Android 4.0.4; ko-kr; SHW-M250S Build/IMM76D) AppleWebKit/534.30"));
        assertEquals(info("Pixel 8", "Android 15"), of("Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"));
    }

    @Test
    void chromesReducedUserAgentNamesNoModelAndAFrozenVersion() {
        assertEquals(info(null, "Android"), of("Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"));
        // Unless the site asked for the model.
        assertEquals(info("SM-S918N", "Android"),
                DeviceName.of("Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36", "\"SM-S918N\""));
        assertEquals(info(null, "Android 14"), of("Mozilla/5.0 (Android 14; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0"));
    }

    @Test
    void appleDevicesNameTheirOsAndOnlySomeAppsTheModel() {
        assertEquals(info(null, "iOS 18.1"), of("Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 Version/18.1 Mobile/15E148 Safari/604.1"));
        assertEquals(info(null, "iOS 17.5"), of("Mozilla/5.0 (iPad; CPU OS 17_5 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148"));
        assertEquals(info("iPhone15,2", "iOS 18.1"), of("SomeApp/3.2 (iPhone15,2; iOS 18.1; Scale/3.00) iPhone OS 18_1 like Mac OS X"));
    }

    @Test
    void computersNameOnlyTheirOs() {
        assertEquals(info(null, "Windows"), of("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0 Safari/537.36"));
        assertEquals(info(null, "macOS"), of("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15"));
        assertEquals(info(null, "ChromeOS"), of("Mozilla/5.0 (X11; CrOS x86_64 14541.0.0) AppleWebKit/537.36 Chrome/131.0 Safari/537.36"));
        assertEquals(info(null, "Linux"), of("Mozilla/5.0 (X11; Ubuntu; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0"));
    }

    @Test
    void namesNothingForOtherClientsOrUnusableValues() {
        assertEquals(DeviceName.Info.NONE, of("okhttp/4.12.0"));
        assertEquals(DeviceName.Info.NONE, of("curl/8.7.1"));
        assertEquals(DeviceName.Info.NONE, of(null));
        assertEquals(DeviceName.Info.NONE, DeviceName.of(null, "\"\""));
        assertEquals(info(null, "Android 14"), of("Mozilla/5.0 (Linux; Android 14; " + "x".repeat(60) + ")"));
        assertEquals(DeviceName.Info.NONE, DeviceName.of(null, "\"a\u0007b\""));
    }
}
