package tricatch.oehostsapp.proxy;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The device model and OS a request names, for the list of devices on the proxy service page:
 * "SM-S918N" / "Android 14", "iPhone15,2" / "iOS 18.1", "Windows". Only a hint for the user (a
 * client can send anything); devices are still told apart by address. Nothing else (browser, app)
 * is taken.
 */
final class DeviceName {

    /** What a request names; either may be null. */
    record Info(String model, String os) {
        static final Info NONE = new Info(null, null);
    }

    /** Longer values are not a model or OS name; they are dropped rather than cut. */
    private static final int MAX = 48;

    private static final Pattern IOS = Pattern.compile("(?:iPhone )?OS (\\d+(?:_\\d+)*) like Mac OS X");
    /** The machine identifier some iOS apps put in their User-Agent ("iPhone15,2", "iPad13,4"). */
    private static final Pattern APPLE_MODEL = Pattern.compile("\\b((?:iPhone|iPad|iPod)\\d+,\\d+)\\b");
    private static final Pattern ANDROID = Pattern.compile("Android(?:\\s+([\\d.]+))?([^)]*)\\)");
    private static final Pattern REDUCED = Pattern.compile(";\\s*K\\s*(?:;|$)");
    private static final Pattern LOCALE = Pattern.compile("[a-z]{2}[-_][a-zA-Z]{2}");

    private DeviceName() {}

    /**
     * @param userAgent the User-Agent header, or null
     * @param chModel   the {@code Sec-CH-UA-Model} header (a quoted string), or null; Chrome sends it
     *                  only to sites that asked for it
     */
    static Info of(String userAgent, String chModel) {
        String model = clean(unquote(chModel));
        if (userAgent == null || userAgent.isBlank()) return new Info(model, null);
        String ua = userAgent.strip();
        String os = null;
        if (ua.contains("iPhone") || ua.contains("iPad") || ua.contains("iPod")) {
            Matcher m = IOS.matcher(ua);
            os = m.find() ? "iOS " + m.group(1).replace('_', '.') : "iOS";
            Matcher id = APPLE_MODEL.matcher(ua);
            if (model == null && id.find()) model = id.group(1);
        } else {
            Matcher a = ANDROID.matcher(ua);
            if (a.find()) {
                String found = androidModel(a.group(2));
                // Chrome's reduced User-Agent sends "K" for the model and a frozen "Android 10".
                boolean reduced = found == null && REDUCED.matcher(a.group(2)).find();
                os = a.group(1) == null || reduced ? "Android" : "Android " + a.group(1);
                if (model == null) model = found;
            } else if (ua.contains("Windows")) {
                os = "Windows";
            } else if (ua.contains("Macintosh") || ua.contains("Mac OS X")) {
                os = "macOS";
            } else if (ua.contains("CrOS")) {
                os = "ChromeOS";
            } else if (ua.contains("Linux") || ua.contains("X11")) {
                os = "Linux";
            }
        }
        return new Info(clean(model), os);
    }

    /** The model among the parts after "Android x.y" ("; SM-S918N Build/UP1A"), or null. */
    private static String androidModel(String parts) {
        String model = null;
        for (String part : parts.split(";")) {
            String p = part.strip();
            int build = p.indexOf(" Build/");
            if (build >= 0) p = p.substring(0, build).strip();
            else if (p.startsWith("Build/")) continue;
            String lower = p.toLowerCase(Locale.ROOT);
            if (p.isEmpty() || p.equals("K") || p.equals("U") || lower.equals("wv") || lower.equals("mobile")
                    || lower.equals("tablet") || lower.startsWith("rv:") || lower.startsWith("linux")
                    || LOCALE.matcher(p).matches()) continue;
            model = p;
        }
        return model;
    }

    private static String unquote(String v) {
        if (v == null) return null;
        String s = v.strip();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1);
        return s;
    }

    /** {@code v} when it can be a name: not blank, not too long, no control characters; else null. */
    private static String clean(String v) {
        if (v == null) return null;
        String s = v.strip();
        if (s.isEmpty() || s.length() > MAX) return null;
        for (int i = 0; i < s.length(); i++) if (Character.isISOControl(s.charAt(i))) return null;
        return s;
    }
}
