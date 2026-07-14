package com.universeai;

import java.util.*;

public class Utils {

    // CLDC 1.1 java.lang.Math has no random()/pow() - only abs/ceil/floor/max/min/sqrt.
    private static Random rng = new Random();

    // ===================== Calculator =====================
    // Supports + - * / with standard precedence, no parentheses (CLDC1.1, no regex).

    public static String calculate(String expr) {
        try {
            String e = expr.trim();
            String lower = e.toLowerCase();

            int sqrtIdx = lower.indexOf("sqrt");
            if (sqrtIdx >= 0) {
                String numPart = (e.substring(0, sqrtIdx) + e.substring(sqrtIdx + 4)).trim();
                double num = Double.parseDouble(numPart);
                return "Square root of " + formatNumber(num) + " is " + formatNumber(Math.sqrt(num));
            }

            int caretIdx = e.indexOf('^');
            if (caretIdx >= 0) {
                double base = Double.parseDouble(e.substring(0, caretIdx).trim());
                double exp = Double.parseDouble(e.substring(caretIdx + 1).trim());
                return formatNumber(base) + " raised to " + formatNumber(exp) + " = " + formatNumber(intPower(base, exp));
            }

            return formatNumber(evalExpression(e));
        } catch (Exception ex) {
            return "Could not calculate that.";
        }
    }

    /** Math.pow() doesn't exist in CLDC 1.1 - manual power for integer exponents. */
    private static double intPower(double base, double exp) {
        int n = (int) exp;
        boolean neg = n < 0;
        if (neg) {
            n = -n;
        }
        double result = 1.0;
        for (int i = 0; i < n; i++) {
            result *= base;
        }
        return neg ? 1.0 / result : result;
    }

    private static double evalExpression(String expr) {
        Vector tokens = tokenize(expr);
        if (tokens.size() == 0) {
            throw new RuntimeException("empty");
        }

        // Pass 1: resolve * and /
        Vector pass1 = new Vector();
        pass1.addElement(new Double(Double.parseDouble((String) tokens.elementAt(0))));
        int i = 1;
        while (i < tokens.size()) {
            String op = (String) tokens.elementAt(i);
            double next = Double.parseDouble((String) tokens.elementAt(i + 1));
            if (op.equals("*") || op.equals("/")) {
                double prev = ((Double) pass1.elementAt(pass1.size() - 1)).doubleValue();
                pass1.removeElementAt(pass1.size() - 1);
                double r = op.equals("*") ? prev * next : prev / next;
                pass1.addElement(new Double(r));
            } else {
                pass1.addElement(op);
                pass1.addElement(new Double(next));
            }
            i += 2;
        }

        // Pass 2: resolve + and -
        double result = ((Double) pass1.elementAt(0)).doubleValue();
        i = 1;
        while (i < pass1.size()) {
            String op = (String) pass1.elementAt(i);
            double next = ((Double) pass1.elementAt(i + 1)).doubleValue();
            if (op.equals("+")) {
                result += next;
            } else if (op.equals("-")) {
                result -= next;
            }
            i += 2;
        }
        return result;
    }

    private static Vector tokenize(String expr) {
        Vector tokens = new Vector();
        StringBuffer num = new StringBuffer();
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == ' ') {
                continue;
            }
            if ((c >= '0' && c <= '9') || c == '.') {
                num.append(c);
            } else if (c == '+' || c == '-' || c == '*' || c == '/') {
                if (c == '-' && num.length() == 0 && tokens.size() == 0) {
                    // leading negative number
                    num.append(c);
                    continue;
                }
                if (num.length() > 0) {
                    tokens.addElement(num.toString());
                    num = new StringBuffer();
                }
                tokens.addElement(String.valueOf(c));
            }
        }
        if (num.length() > 0) {
            tokens.addElement(num.toString());
        }
        return tokens;
    }

    public static String formatNumber(double d) {
        long rounded = (long) (d * 100000 + (d >= 0 ? 0.5 : -0.5));
        double trimmed = rounded / 100000.0;
        String s = String.valueOf(trimmed);
        int dot = s.indexOf('.');
        if (dot >= 0) {
            int end = s.length();
            while (end > dot + 2 && s.charAt(end - 1) == '0') {
                end--;
            }
            s = s.substring(0, end);
        }
        return s;
    }

    // ===================== Unit Converter =====================
    // Usage: convert <value> <unit> to <unit>

    public static String convert(String args) {
        Vector parts = StringUtil.split(args.trim(), ' ');
        if (parts.size() < 4) {
            return "Usage: convert <value> <unit> to <unit>";
        }
        double value;
        try {
            value = Double.parseDouble((String) parts.elementAt(0));
        } catch (Exception e) {
            return "Invalid number.";
        }
        String from = ((String) parts.elementAt(1)).toLowerCase();
        String to = ((String) parts.elementAt(parts.size() - 1)).toLowerCase();

        double result = convertUnits(value, from, to);
        if (result != result) { // NaN check (no Double.isNaN in some CLDC builds, but it's fine in CLDC1.1 actually)
            return "Unsupported unit conversion: " + from + " to " + to;
        }
        return formatNumber(value) + " " + from + " = " + formatNumber(result) + " " + to;
    }

    private static double convertUnits(double v, String from, String to) {
        double meters = toMeters(v, from);
        if (meters == meters) { // not NaN
            double out = fromMeters(meters, to);
            if (out == out) {
                return out;
            }
        }
        double grams = toGrams(v, from);
        if (grams == grams) {
            return fromGrams(grams, to);
        }
        return Double.NaN;
    }

    private static double toMeters(double v, String unit) {
        if (unit.equals("km")) return v * 1000.0;
        if (unit.equals("m")) return v;
        if (unit.equals("cm")) return v / 100.0;
        if (unit.equals("mm")) return v / 1000.0;
        if (unit.equals("miles") || unit.equals("mi")) return v * 1609.344;
        if (unit.equals("ft") || unit.equals("feet")) return v * 0.3048;
        if (unit.equals("in") || unit.equals("inches")) return v * 0.0254;
        if (unit.equals("yd") || unit.equals("yards")) return v * 0.9144;
        return Double.NaN;
    }

    private static double fromMeters(double m, String unit) {
        if (unit.equals("km")) return m / 1000.0;
        if (unit.equals("m")) return m;
        if (unit.equals("cm")) return m * 100.0;
        if (unit.equals("mm")) return m * 1000.0;
        if (unit.equals("miles") || unit.equals("mi")) return m / 1609.344;
        if (unit.equals("ft") || unit.equals("feet")) return m / 0.3048;
        if (unit.equals("in") || unit.equals("inches")) return m / 0.0254;
        if (unit.equals("yd") || unit.equals("yards")) return m / 0.9144;
        return Double.NaN;
    }

    private static double toGrams(double v, String unit) {
        if (unit.equals("kg")) return v * 1000.0;
        if (unit.equals("g")) return v;
        if (unit.equals("lb") || unit.equals("lbs") || unit.equals("pounds")) return v * 453.592;
        if (unit.equals("oz") || unit.equals("ounces")) return v * 28.3495;
        return Double.NaN;
    }

    private static double fromGrams(double g, String unit) {
        if (unit.equals("kg")) return g / 1000.0;
        if (unit.equals("g")) return g;
        if (unit.equals("lb") || unit.equals("lbs") || unit.equals("pounds")) return g / 453.592;
        if (unit.equals("oz") || unit.equals("ounces")) return g / 28.3495;
        return Double.NaN;
    }

    // ===================== Jokes / Facts =====================

    private static final String[] JOKES = {
        "Why do programmers prefer dark mode? Because light attracts bugs.",
        "I told my computer I needed a break, and it froze immediately.",
        "Why did the J2ME developer cross the road? To catch an exception on the other side.",
        "There are 10 types of people: those who understand binary and those who don't.",
        "Why was the phone cold? It left its case at home."
    };

    public static String randomJoke() {
        return JOKES[rng.nextInt(JOKES.length)];
    }

    private static final String[] FACTS = {
        "Honey never spoils if stored properly.",
        "Octopuses have three hearts.",
        "A bolt of lightning is hotter than the surface of the sun.",
        "Bananas are berries, but strawberries are not.",
        "The first computer mouse was made of wood."
    };

    public static String randomFact() {
        return FACTS[rng.nextInt(FACTS.length)];
    }

    // ===================== Dictionary =====================

    private static Hashtable dictionary;

    static {
        dictionary = new Hashtable();
        dictionary.put("hello", "An expression used as a greeting.");
        dictionary.put("gravity", "The force that attracts objects toward each other.");
        dictionary.put("java", "A programming language used to build platform-independent apps.");
        dictionary.put("offline", "Not connected to or requiring the internet.");
        dictionary.put("plugin", "A small piece of software that adds a new feature to a program.");
    }

    public static String define(String word) {
        word = word.trim().toLowerCase();
        if (word.length() == 0) {
            return "Usage: define <word>";
        }
        String def = (String) dictionary.get(word);
        return def == null ? "I don't have a definition for '" + word + "' yet." : def;
    }

    public static void learnWord(String word, String definition) {
        dictionary.put(word.trim().toLowerCase(), definition);
    }

    // ===================== Grammar (naive) =====================

    public static String fixGrammar(String text) {
        Vector words = StringUtil.split(text.trim(), ' ');
        StringBuffer out = new StringBuffer();
        for (int i = 0; i < words.size(); i++) {
            String w = (String) words.elementAt(i);
            if (w.equalsIgnoreCase("i")) {
                w = "I";
            }
            if (w.equalsIgnoreCase("is") && i > 0 && ((String) words.elementAt(i - 1)).equalsIgnoreCase("i")) {
                w = "am";
            }
            out.append(w);
            if (i < words.size() - 1) {
                out.append(' ');
            }
        }
        if (out.length() > 0) {
            out.setCharAt(0, Character.toUpperCase(out.charAt(0)));
        }
        return out.toString();
    }

    // ===================== Weather (via proxy, wttr.in text mode) =====================

    public static String weather(String location) {
        location = location.trim();
        if (location.length() == 0) {
            location = "London";
        }
        String url = "http://wttr.in/" + StringUtil.urlEncode(location) + "?format=3";
        String result = HttpHelper.get(url);
        return result == null ? "Could not fetch weather (offline or server unavailable)." : result.trim();
    }

    // ===================== Text Utilities =====================

    public static String reverse(String text) {
        StringBuffer sb = new StringBuffer();
        for (int i = text.length() - 1; i >= 0; i--) {
            sb.append(text.charAt(i));
        }
        return sb.toString();
    }

    public static String countWords(String text) {
        int count = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != ' ') {
                if (!inWord) {
                    inWord = true;
                    count++;
                }
            } else {
                inWord = false;
            }
        }
        return "Word count: " + count;
    }

    public static String toUpperCase(String text) {
        return text.toUpperCase();
    }

    public static String toLowerCase(String text) {
        return text.toLowerCase();
    }

    /** Naive tag stripper - drops anything between '<' and '>', keeps everything else. */
    public static String stripHtml(String text) {
        StringBuffer result = new StringBuffer();
        boolean inTag = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '<') {
                inTag = true;
            } else if (c == '>') {
                inTag = false;
            } else if (!inTag) {
                result.append(c);
            }
        }
        return result.toString();
    }

    // ===================== ASCII Art =====================

    public static String drawAscii(String what) {
        what = what.trim().toLowerCase();
        if (what.equals("robot")) {
            return " ____\n/    \\\n| o  o |\n|  __  |\n|_|  |_|";
        }
        if (what.equals("cat")) {
            return "/\\_/\\\n( o.o )\n > ^ <";
        }
        if (what.equals("heart")) {
            return " ** **\n*******\n *****\n  ***\n   *";
        }
        return "I don't know how to draw that yet.";
    }
}
