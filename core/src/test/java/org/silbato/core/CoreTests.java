package org.silbato.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Dependency-free tests for the matching core. Run with:
 *   ./scripts/test-core.sh
 * (compiles with javac and runs this main; no Gradle or Android SDK needed)
 */
public final class CoreTests {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        normalizer();
        delimiterAndQuotes();
        detectsStandardHeaders();
        detectsSpanishHeaders();
        detectsWithoutHeader();
        picksPlateOverOtherIdColumns();
        matcherStrengths();
        trackerNeedsConsensus();
        locationPolicy();
        multipleLists();
        csvExport();
        if (args.length > 0) xlsxFile(Paths.get(args[0]));
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void normalizer() {
        eq("7ABC123", PlateNormalizer.normalize(" 7abc-123 "), "normalize strips spaces/dashes");
        eq(PlateNormalizer.canonical("8OS1"), PlateNormalizer.canonical("B0S1"), "canonical folds 8/B 0/O");
        ok(PlateNormalizer.looksLikePlate("7ABC123"), "plate-like");
        ok(!PlateNormalizer.looksLikePlate("White Ford Explorer seen downtown"), "sentence is not a plate");
        ok(!PlateNormalizer.looksLikePlate("FORD"), "word without digits is not a plate");
    }

    static void delimiterAndQuotes() {
        Table t = SpreadsheetReader.readDelimited("Placa;Notas\n\"7ABC123\";\"blanca; con \"\"vidrios\"\" oscuros\"\n");
        eq("blanca; con \"vidrios\" oscuros", t.cell(1, 1), "semicolon delimiter with quoted field");
        Table tsv = SpreadsheetReader.readDelimited("plate\tcolor\r\n8XYZ221\twhite\r\n");
        eq("white", tsv.cell(1, 1), "tab delimiter with CRLF");
    }

    static void detectsStandardHeaders() {
        Table t = SpreadsheetReader.readDelimited(
                "Date Confirmed,License Plate,State,Make,Model,Color,Notes\n" +
                "2026-11-02,8ABC123,CA,Ford,Explorer,White,tinted windows\n" +
                "2026-11-05,7XYZ 889,CA,Chevrolet,Tahoe,Black,\n" +
                "2026-11-09,ABC1234,AZ,Dodge,Durango,Silver,roof rack\n");
        ColumnMapping m = ColumnDetector.detect(t);
        eq(1, m.plate, "plate column found by header");
        eq(3, m.make, "make"); eq(4, m.model, "model"); eq(5, m.color, "color");
        eq(2, m.state, "state"); eq(6, m.notes, "notes"); eq(0, m.confirmed, "confirmed date");
        Watchlist w = Watchlist.from(t, m);
        eq(3, w.size(), "three entries");
        eq("7XYZ889", w.entries.get(1).plate, "plate normalized on import");
    }

    static void detectsSpanishHeaders() {
        Table t = SpreadsheetReader.readDelimited(
                "Matrícula,Marca,Color,Comentarios\n" +
                "6TRK 552,Ford,Gris,camioneta sin placas delanteras\n" +
                "4MNB771,Chevy,Negro,\n");
        ColumnMapping m = ColumnDetector.detect(t);
        eq(0, m.plate, "Spanish plate header with accent");
        eq(1, m.make, "marca"); eq(2, m.color, "color"); eq(3, m.notes, "comentarios");
    }

    static void detectsWithoutHeader() {
        Table t = SpreadsheetReader.readDelimited(
                "white ford explorer,8ABC123\nblack tahoe,7XYZ889\nsilver durango,ABC1234\n");
        ColumnMapping m = ColumnDetector.detect(t);
        ok(!m.hasHeader, "no header detected");
        eq(1, m.plate, "plate column found by values alone");
        eq(3, Watchlist.from(t, m).size(), "all rows imported when no header");
    }

    static void picksPlateOverOtherIdColumns() {
        Table t = SpreadsheetReader.readDelimited(
                "id,report date,tag,vehicle\n" +
                "1,11/02/2026,8ABC123,White Ford Explorer\n" +
                "2,11/05/2026,7XYZ889,Black Chevy Tahoe\n");
        ColumnMapping m = ColumnDetector.detect(t);
        eq(2, m.plate, "'tag' header beats numeric id and dates");
    }

    static void matcherStrengths() {
        Table t = SpreadsheetReader.readDelimited("plate\n8ABC123\nOSB4421\nXY12\n");
        PlateMatcher pm = new PlateMatcher(Watchlist.from(t, ColumnDetector.detect(t)), true);
        eq(PlateMatcher.Strength.EXACT, pm.match("8abc 123").strength, "exact after cleaning");
        eq(PlateMatcher.Strength.CONFUSABLE, pm.match("BABC123").strength, "8 read as B");
        eq(PlateMatcher.Strength.CONFUSABLE, pm.match("0S84421").strength, "O/0 and B/8 together");
        eq(PlateMatcher.Strength.NEAR, pm.match("8ABC12").strength, "dropped last character");
        eq(PlateMatcher.Strength.NEAR, pm.match("8ABX123").strength, "one wrong character");
        ok(pm.match("XY13") == null, "short plates get no fuzzy matching");
        ok(pm.match("5KLM900") == null, "unrelated plate does not match");
        PlateMatcher strict = new PlateMatcher(Watchlist.from(t, ColumnDetector.detect(t)), false);
        ok(strict.match("8ABX123") == null, "near matching can be disabled");
    }

    static void trackerNeedsConsensus() {
        Table t = SpreadsheetReader.readDelimited("plate\n8ABC123\n");
        PlateMatcher pm = new PlateMatcher(Watchlist.from(t, ColumnDetector.detect(t)), true);
        SightingTracker st = new SightingTracker(new SightingTracker.Config());
        PlateMatcher.Match m = pm.match("8ABC123");
        ok(!st.offer(m, 0.7f, 0), "one weak read does not alert");
        ok(!st.offer(m, 0.7f, 500), "two reads do not alert");
        ok(st.offer(m, 0.7f, 900), "third read within window alerts");
        ok(!st.offer(m, 0.99f, 60_000), "cooldown suppresses repeat alert");
        st.reset();
        ok(st.offer(m, 0.99f, 0), "single strong exact read alerts");
        st.reset();
        ok(!st.offer(m, 0.7f, 0), "read 1");
        ok(!st.offer(m, 0.7f, 5000), "reads too far apart do not combine");
    }

    static void locationPolicy() {
        double[] a = LocationPolicy.AREA.apply(36.974117, -122.030792);
        eq(36.97, a[0], "area rounds lat"); eq(-122.03, a[1], "area rounds lon");
        ok(LocationPolicy.NONE.apply(1, 1) == null, "none drops location");
    }

    static void multipleLists() {
        Table a = SpreadsheetReader.readDelimited("plate,color\n8ABC123,white\n7XYZ889,black\n");
        Table b = SpreadsheetReader.readDelimited("Placa,Marca\n7XYZ889,Ford\n4MNB771,Chevy\n");
        Watchlist wa = Watchlist.from(a, ColumnDetector.detect(a), "Network A");
        Watchlist wb = Watchlist.from(b, ColumnDetector.detect(b), "Red B");
        Watchlist all = Watchlist.combine(java.util.Arrays.asList(wa, wb));
        eq(3, all.size(), "combined list de-duplicates plates");
        PlateMatcher pm = new PlateMatcher(all, true);
        eq("Network A, Red B", pm.match("7XYZ889").entry.listName, "shared plate names both lists");
        eq("Red B", pm.match("4MNB771").entry.listName, "single-list plate names its list");
        Table b2 = SpreadsheetReader.readDelimited("Placa\n7XYZ889\n5NEW123\n6NEW456\n");
        int[] d = Watchlist.diff(wb, Watchlist.from(b2, ColumnDetector.detect(b2), "Red B"));
        eq(2, d[0], "diff: plates added"); eq(1, d[1], "diff: plates removed");
    }

    static void csvExport() {
        java.util.List<MatchLog.Row> rows = new java.util.ArrayList<>();
        rows.add(new MatchLog.Row(0L, "Net, A", "8ABC123", "EXACT", "36.97, -122.03", "=white \"Ford\""));
        String csv = MatchLog.csv(rows);
        ok(csv.startsWith("time_utc,list,listed_plate"), "csv header");
        ok(csv.contains("1970-01-01T00:00:00Z,\"Net, A\",8ABC123"), "csv quoting and UTC time");
        ok(csv.contains("\"'=white \"\"Ford\"\"\""), "csv defuses formulas and escapes quotes");
        ok(csv.contains("listing_status,agents_observed"), "csv has listing status and agents observed columns");
        ok(csv.contains(",not noted"), "csv default: agents not noted");
        rows.clear();
        rows.add(new MatchLog.Row(0L, "N", "8ABC123", "EXACT", "", "white Ford", "suspected", true));
        String csv2 = MatchLog.csv(rows);
        ok(csv2.contains(",suspected,yes"), "csv carries listing status and agents observed");
    }

    static void xlsxFile(Path p) throws Exception {
        Table t = SpreadsheetReader.read(Files.readAllBytes(p), p.getFileName().toString());
        ColumnMapping m = ColumnDetector.detect(t);
        eq(2, m.plate, "xlsx: plate column");
        Watchlist w = Watchlist.from(t, m);
        eq(3, w.size(), "xlsx: entries");
        eq("8ABC123", w.entries.get(0).plate, "xlsx: shared string plate");
        eq("Ford", w.entries.get(0).make, "xlsx: make");
    }

    // --- tiny assertion helpers ---
    static void ok(boolean cond, String name) { if (cond) passed++; else { failed++; System.out.println("FAIL: " + name); } }
    static void eq(Object exp, Object act, String name) {
        boolean same = exp == null ? act == null : exp.equals(act);
        if (same) passed++; else { failed++; System.out.println("FAIL: " + name + " expected <" + exp + "> got <" + act + ">"); }
    }
}
