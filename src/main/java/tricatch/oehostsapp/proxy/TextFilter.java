package tricatch.oehostsapp.proxy;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * One filter expression of the Network tab, found anywhere in a text, ignoring case:
 * <ul>
 *   <li>{@code /.../}: a Java regular expression ({@code (?-i)} turns case back on);</li>
 *   <li>anything else: plain text where {@code *} stands for any run of characters (line breaks too).</li>
 * </ul>
 * A blank expression (or {@code //}) is no filter: {@link #parse} returns null.
 */
public final class TextFilter {

    /** A search took longer than its time on one text. */
    public static final class TooSlow extends RuntimeException {
        TooSlow() {
            super(null, null, false, false);
        }
    }

    private final Pattern pattern;
    private final boolean regex;

    private TextFilter(Pattern pattern, boolean regex) {
        this.pattern = pattern;
        this.regex = regex;
    }

    /** The filter of {@code text}, or null when it filters nothing; a bad regular expression throws. */
    public static TextFilter parse(String text) throws PatternSyntaxException {
        if (text == null) return null;
        String t = text.strip();
        if (t.isEmpty()) return null;
        int flags = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        if (t.length() >= 2 && t.startsWith("/") && t.endsWith("/")) {
            String body = t.substring(1, t.length() - 1);
            return body.isEmpty() ? null : new TextFilter(Pattern.compile(body, flags), true);
        }
        StringBuilder re = new StringBuilder();
        int from = 0;
        for (int star; (star = t.indexOf('*', from)) >= 0; from = star + 1) {
            if (star > from) re.append(Pattern.quote(t.substring(from, star)));
            re.append(".*?");
        }
        if (from < t.length()) re.append(Pattern.quote(t.substring(from)));
        String s = re.toString();
        // Only stars: everything matches, so it filters nothing.
        if (s.replace(".*?", "").isEmpty()) return null;
        return new TextFilter(Pattern.compile(s, flags | Pattern.DOTALL), false);
    }

    public boolean regex() {
        return regex;
    }

    /**
     * Whether the expression is found in {@code text}. A search still running at {@code deadline}
     * ({@link System#nanoTime}) throws {@link TooSlow}: a regular expression can backtrack without end,
     * and a {@code *} between two words that are rarely both there makes a long text slow too.
     */
    public boolean find(CharSequence text, long deadline) {
        if (text == null) return false;
        Matcher m = pattern.matcher(new Timed(text, deadline));
        return m.find();
    }

    @Override
    public String toString() {
        return pattern.pattern() + (regex ? " (regex)" : "");
    }

    /** A text that stops a search past its deadline: the matcher reads it one char at a time. */
    private static final class Timed implements CharSequence {
        private final CharSequence s;
        private final long deadline;
        private int reads;

        Timed(CharSequence s, long deadline) {
            this.s = s;
            this.deadline = deadline;
        }

        @Override
        public char charAt(int index) {
            if ((++reads & 0xfff) == 0 && System.nanoTime() - deadline > 0) throw new TooSlow();
            return s.charAt(index);
        }

        @Override
        public int length() {
            return s.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Timed(s.subSequence(start, end), deadline);
        }

        @Override
        public String toString() {
            return s.toString();
        }
    }
}
