package org.silbato.core;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * CSV export of confirmed matches only. There is no way to put a non-matching plate in here:
 * the only input is rows built from matches that already passed the watchlist.
 */
public final class MatchLog {

    private MatchLog() {}

    public static final class Row {
        public final long timeMillis;
        public final String list, listedPlate, matchType, area, vehicle;
        /** What the list says about this vehicle (for example confirmed or suspected), if it has such a column. */
        public final String listingStatus;
        /** Whether the person who verified the match noted agents in or with the vehicle. */
        public final boolean agentsObserved;
        public Row(long timeMillis, String list, String listedPlate, String matchType, String area, String vehicle,
                   String listingStatus, boolean agentsObserved) {
            this.timeMillis = timeMillis; this.list = list; this.listedPlate = listedPlate;
            this.matchType = matchType; this.area = area; this.vehicle = vehicle;
            this.listingStatus = listingStatus == null ? "" : listingStatus; this.agentsObserved = agentsObserved;
        }
        public Row(long timeMillis, String list, String listedPlate, String matchType, String area, String vehicle) {
            this(timeMillis, list, listedPlate, matchType, area, vehicle, "", false);
        }
    }

    public static String csv(List<Row> rows) {
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        StringBuilder sb = new StringBuilder("time_utc,list,listed_plate,match_type,area,listed_vehicle,listing_status,agents_observed\r\n");
        for (Row r : rows) {
            sb.append(iso.format(new Date(r.timeMillis))).append(',')
              .append(cell(r.list)).append(',')
              .append(cell(r.listedPlate)).append(',')
              .append(cell(r.matchType)).append(',')
              .append(cell(r.area)).append(',')
              .append(cell(r.vehicle)).append(',')
              .append(cell(r.listingStatus)).append(',')
              .append(r.agentsObserved ? "yes" : "not noted")
              .append("\r\n");
        }
        return sb.toString();
    }

    /** Quote when needed, and defuse spreadsheet formulas (a cell starting with = + - @ would run in Excel). */
    static String cell(String v) {
        if (v == null) v = "";
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) v = "'" + v;
        if (v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
            v = "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }
}
