/*
 * Licensed under the Apache License, Version 2.0.
 */
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

/**
 * Build-time manifest fix for re-packaged upstream bundles. Rewrites the version range of selected
 * Import-Package clauses and leaves every other header and clause untouched.
 *
 * <pre>
 * java FixImportRanges.java &lt;in MANIFEST.MF&gt; &lt;out MANIFEST.MF&gt; "&lt;rule&gt; [&lt;rule&gt; ...]"
 *   rule = &lt;package prefix&gt;=&lt;from range&gt;&gt;&lt;to range&gt;   e.g. jakarta.xml.bind=[5,6)&gt;[4,5)
 * </pre>
 *
 * A rule applies to clauses whose package equals the prefix or starts with "prefix." and whose
 * version attribute is exactly the "from" range. A rule that matches nothing fails the build: it
 * means upstream changed (usually fixed) the manifest and the re-package should be revisited.
 */
public class FixImportRanges {

    record Rule(String prefix, String from, String to) {
        static Rule parse(String text) {
            int eq = text.indexOf('=');
            int gt = text.lastIndexOf('>');
            if (eq < 1 || gt < eq) {
                throw new IllegalArgumentException("bad rule '" + text + "', expected prefix=[from)>[to)");
            }
            return new Rule(text.substring(0, eq), text.substring(eq + 1, gt), text.substring(gt + 1));
        }

        boolean covers(String pkg) {
            return pkg.equals(prefix) || pkg.startsWith(prefix + ".");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("usage: FixImportRanges <in> <out> \"<rule> [<rule>...]\"");
        }
        List<Rule> rules = new ArrayList<>();
        for (String r : args[2].trim().split("\\s+")) {
            rules.add(Rule.parse(r));
        }
        Manifest manifest;
        try (InputStream in = new FileInputStream(args[0])) {
            manifest = new Manifest(in);
        }
        Attributes main = manifest.getMainAttributes();
        String imports = main.getValue("Import-Package");
        if (imports == null) {
            throw new IllegalStateException(args[0] + " has no Import-Package header");
        }
        int[] hits = new int[rules.size()];
        List<String> clauses = splitClauses(imports);
        for (int i = 0; i < clauses.size(); i++) {
            clauses.set(i, fix(clauses.get(i), rules, hits));
        }
        for (int r = 0; r < rules.size(); r++) {
            Rule rule = rules.get(r);
            if (hits[r] == 0) {
                throw new IllegalStateException("rule " + rule.prefix() + "=" + rule.from() + ">" + rule.to()
                        + " matched no Import-Package clause: upstream manifest changed, revisit this re-package");
            }
            System.out.println("[FixImportRanges] " + rule.prefix() + " " + rule.from() + " -> " + rule.to()
                    + " : " + hits[r] + " clause(s)");
        }
        main.putValue("Import-Package", String.join(",", clauses));
        try (OutputStream out = new FileOutputStream(args[1])) {
            manifest.write(out);
        }
    }

    /** Splits a header on commas that are outside double quotes (version ranges contain commas). */
    static List<String> splitClauses(String header) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (char c : header.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            }
            if (c == ',' && !quoted) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    static String fix(String clause, List<Rule> rules, int[] hits) {
        String[] parts = clause.split(";");
        List<String> packages = new ArrayList<>();
        for (String p : parts) {
            if (p.contains("=")) {
                break;
            }
            packages.add(p.trim());
        }
        for (int r = 0; r < rules.size(); r++) {
            Rule rule = rules.get(r);
            if (packages.stream().noneMatch(rule::covers)) {
                continue;
            }
            String from = "version=\"" + rule.from() + "\"";
            if (clause.contains(from)) {
                hits[r]++;
                return clause.replace(from, "version=\"" + rule.to() + "\"");
            }
        }
        return clause;
    }
}
