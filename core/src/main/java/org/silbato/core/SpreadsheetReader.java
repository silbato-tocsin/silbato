package org.silbato.core;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Reads whatever spreadsheet a network hands over: CSV, TSV, semicolon-separated text, or .xlsx.
 * No fixed format is required; column meaning is worked out later by ColumnDetector.
 *
 * No third-party libraries, so it runs unchanged on Android, desktop, or a future dashcam port.
 */
public final class SpreadsheetReader {

    private SpreadsheetReader() {}

    public static Table read(byte[] data, String fileName) throws IOException {
        if (isZip(data)) return readXlsx(data);
        return readDelimited(new String(stripBom(data), StandardCharsets.UTF_8));
    }

    public static Table read(InputStream in, String fileName) throws IOException {
        return read(readAll(in), fileName);
    }

    // ---------- delimited text ----------

    public static Table readDelimited(String text) {
        char delim = guessDelimiter(text);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') { field.append('"'); i++; }
                    else inQuotes = false;
                } else field.append(c);
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == delim) {
                row.add(field.toString()); field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(field.toString()); field.setLength(0);
                rows.add(row); row = new ArrayList<>();
            } else field.append(c);
        }
        if (field.length() > 0 || !row.isEmpty()) { row.add(field.toString()); rows.add(row); }
        return new Table(rows);
    }

    static char guessDelimiter(String text) {
        int end = Math.min(text.length(), 4000);
        String sample = text.substring(0, end);
        char[] candidates = {',', '\t', ';', '|'};
        char best = ',';
        int bestCount = -1;
        for (char d : candidates) {
            int count = 0;
            boolean q = false;
            for (int i = 0; i < sample.length(); i++) {
                char c = sample.charAt(i);
                if (c == '"') q = !q;
                else if (c == d && !q) count++;
            }
            if (count > bestCount) { bestCount = count; best = d; }
        }
        return best;
    }

    // ---------- xlsx ----------

    static Table readXlsx(byte[] data) throws IOException {
        Map<String, byte[]> parts = new HashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                if (name.equals("xl/sharedStrings.xml") || name.startsWith("xl/worksheets/sheet")
                        || name.equals("xl/workbook.xml") || name.equals("xl/_rels/workbook.xml.rels")) {
                    parts.put(name, readAll(zin));
                }
            }
        }
        try {
            List<String> shared = new ArrayList<>();
            if (parts.containsKey("xl/sharedStrings.xml")) {
                Document d = parse(parts.get("xl/sharedStrings.xml"));
                NodeList sis = d.getElementsByTagNameNS("*", "si");
                for (int i = 0; i < sis.getLength(); i++) shared.add(textOf((Element) sis.item(i), "t"));
            }
            byte[] sheet = parts.get(firstSheetPath(parts));
            if (sheet == null) throw new IOException("No worksheet found in spreadsheet");
            Document d = parse(sheet);
            TreeMap<Integer, TreeMap<Integer, String>> grid = new TreeMap<>();
            NodeList cells = d.getElementsByTagNameNS("*", "c");
            int autoRow = 0;
            for (int i = 0; i < cells.getLength(); i++) {
                Element c = (Element) cells.item(i);
                String ref = c.getAttribute("r");
                int[] rc = ref.isEmpty() ? new int[]{autoRow, 0} : parseRef(ref);
                String type = c.getAttribute("t");
                String value;
                if ("s".equals(type)) {
                    String v = textOf(c, "v");
                    int idx = v.isEmpty() ? -1 : Integer.parseInt(v.trim());
                    value = idx >= 0 && idx < shared.size() ? shared.get(idx) : "";
                } else if ("inlineStr".equals(type)) {
                    value = textOf(c, "t");
                } else {
                    value = textOf(c, "v");
                }
                grid.computeIfAbsent(rc[0], k -> new TreeMap<>()).put(rc[1], value);
            }
            List<List<String>> rows = new ArrayList<>();
            for (TreeMap<Integer, String> r : grid.values()) {
                int max = r.lastKey();
                List<String> row = new ArrayList<>();
                for (int col = 0; col <= max; col++) row.add(r.getOrDefault(col, ""));
                rows.add(row);
            }
            return new Table(rows);
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("Could not read spreadsheet: " + ex.getMessage(), ex);
        }
    }

    /** Resolve the first sheet listed in the workbook; fall back to the lowest-numbered sheet file. */
    private static String firstSheetPath(Map<String, byte[]> parts) {
        try {
            if (parts.containsKey("xl/workbook.xml") && parts.containsKey("xl/_rels/workbook.xml.rels")) {
                Document wb = parse(parts.get("xl/workbook.xml"));
                NodeList sheets = wb.getElementsByTagNameNS("*", "sheet");
                if (sheets.getLength() > 0) {
                    Element s = (Element) sheets.item(0);
                    String rid = s.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id");
                    Document rels = parse(parts.get("xl/_rels/workbook.xml.rels"));
                    NodeList rs = rels.getElementsByTagNameNS("*", "Relationship");
                    for (int i = 0; i < rs.getLength(); i++) {
                        Element r = (Element) rs.item(i);
                        if (r.getAttribute("Id").equals(rid)) {
                            String target = r.getAttribute("Target");
                            if (target.startsWith("/")) target = target.substring(1);
                            else target = "xl/" + target;
                            if (parts.containsKey(target)) return target;
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        String best = null;
        for (String k : parts.keySet()) {
            if (k.startsWith("xl/worksheets/sheet") && (best == null || k.compareTo(best) < 0)) best = k;
        }
        return best;
    }

    static int[] parseRef(String ref) {
        int col = 0, i = 0;
        while (i < ref.length() && Character.isLetter(ref.charAt(i))) {
            col = col * 26 + (Character.toUpperCase(ref.charAt(i)) - 'A' + 1);
            i++;
        }
        int row = Integer.parseInt(ref.substring(i)) - 1;
        return new int[]{row, col - 1};
    }

    private static String textOf(Element parent, String localName) {
        NodeList ts = parent.getElementsByTagNameNS("*", localName);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ts.getLength(); i++) {
            Node n = ts.item(i);
            // skip phonetic runs inside shared strings
            Node p = n.getParentNode();
            if (p != null && "rPh".equals(p.getLocalName())) continue;
            sb.append(n.getTextContent());
        }
        return sb.toString();
    }

    private static Document parse(byte[] xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setExpandEntityReferences(false);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Exception ignored) { }
        DocumentBuilder b = f.newDocumentBuilder();
        return b.parse(new ByteArrayInputStream(xml));
    }

    // ---------- helpers ----------

    private static boolean isZip(byte[] d) {
        return d.length > 3 && d[0] == 'P' && d[1] == 'K' && d[2] == 3 && d[3] == 4;
    }

    private static byte[] stripBom(byte[] d) {
        if (d.length >= 3 && (d[0] & 0xFF) == 0xEF && (d[1] & 0xFF) == 0xBB && (d[2] & 0xFF) == 0xBF) {
            byte[] out = new byte[d.length - 3];
            System.arraycopy(d, 3, out, 0, out.length);
            return out;
        }
        return d;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
