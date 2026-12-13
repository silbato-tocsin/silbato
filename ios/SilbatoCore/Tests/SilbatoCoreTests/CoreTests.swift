import XCTest
@testable import SilbatoCore

final class CoreTests: XCTestCase {

    // A small .xlsx (shared strings, deflated) built outside Swift: header Plate/Make/Color/Notes and 3 rows.
    static let xlsxBase64 = "UEsDBBQAAAAIAEZxjV3muHRrXgAAAGIAAAATAAAAW0NvbnRlbnRfVHlwZXNdLnhtbBXMyw2DMAwA0FVQ7sSBQw8VnyVYIIpcQMR2FFsobI/6BnjT2ih3N1Y9hWc3+ODWZdqegto1yqyzO8zKF0DTgRTVS0FulH9SKZp6qTuUmK64I4whfCAJG7L19j8cLC9QSwMEFAAAAAgARnGNXR08B8ixAAAACgEAAA8AAAB4bC93b3JrYm9vay54bWyNj81qwzAQhF9F7L2W3UMJxnIuoZBzmwdQrHUsot01u2rrxy/Nz72nGQbmG2bYb1TcN6pl4QBd04JDniRlvgQ4fb6/7GA/Dj+i17PI1W1U2AIsta699zYtSNEaWZE3KrMoxWqN6MXbqhiTLYiVin9t2zdPMTPcCb3+hyHznCc8yPRFyPUOUSyxZmFb8mowDrcFe6jjSBjg48934G7ZMQXowGmfUwA9pg78OPhnzT+fjb9QSwMEFAAAAAgARnGNXfCmYoGrAAAAFwEAABoAAAB4bC9fcmVscy93b3JrYm9vay54bWwucmVsc43PwWrDMBAE0F8Re6/XzqGUYjmXEMi1uB8g5LUsImmFVm2Uvw/kEBLooaeBObxhxn2LQf1SEc9Jw9D1oChZXnxyGr7n49sH7Kfxi4KpnpNsPotqMSTRsNWaPxHFbhSNdJwptRhWLtFU6bg4zMaejSPc9f07lmcDXk11WjSU0zKAmq+Z/mPzunpLB7Y/kVL9YwIvXM6yEVVQsymOqoZHJXiPoWsxAE4jvjycblBLAwQUAAAACABGcY1dw3d/vNEAAAC2AQAAFAAAAHhsL3NoYXJlZFN0cmluZ3MueG1sZdBNT8MwDAbgv1LlTpMVCVaUZmITgwsIiSI+blHrrRFJXMUGun+PECeS6/Na9ivrzRJ89QWJHMZOrGolKogDji4eO/Hc78/WYmM0EVdL8JE6MTHPV1LSMEGwVOMMcQn+gClYphrTUdKcwI40AXDwslHqQgbrojCanNFsHr1l0JKNlr/wh/f2o7Adekw5PiAD5bi+3u5WzXnOe0xjbi+TK68TQKz42w1Fcvn69t62bc49npBtrrfJnorJm6e+UqrJ/Q7jWCzY+s+iweHfZyQRmx9QSwMEFAAAAAgARnGNXSZtQeLpAAAAgwIAABgAAAB4bC93b3Jrc2hlZXRzL3NoZWV0MS54bWxt0tFugyAUgOFXMed+Amq7bgGatc2eYHsAYlk1EzBA1Mdv1izkQHpn+A7hF+XHzUzVon0YnRXAagqVtr27jvYm4Pvr8+UAR8lX53/DoHWsNjPZIGCIcX4nJPSDNirUbtZ2M9OP80bFUDt/I2H2Wl0fm8xEGkr3xKjRguSPtYuKSnLv1soLYCB5//fwwaCKAgJIvkjKySI56f/thI3ldsbW5HbB1iYj3q0poEkBDRruigBsuyIA274IwPb6PKBNAS0aPhQB2N6KAGyMPj+lS6d0eLq4zFOGxW2eM2yLN82wKyII+vAk/VHyDlBLAQIUAxQAAAAIAEZxjV3muHRrXgAAAGIAAAATAAAAAAAAAAAAAACAAQAAAABbQ29udGVudF9UeXBlc10ueG1sUEsBAhQDFAAAAAgARnGNXR08B8ixAAAACgEAAA8AAAAAAAAAAAAAAIABjwAAAHhsL3dvcmtib29rLnhtbFBLAQIUAxQAAAAIAEZxjV3wpmKBqwAAABcBAAAaAAAAAAAAAAAAAACAAW0BAAB4bC9fcmVscy93b3JrYm9vay54bWwucmVsc1BLAQIUAxQAAAAIAEZxjV3Dd3+80QAAALYBAAAUAAAAAAAAAAAAAACAAVACAAB4bC9zaGFyZWRTdHJpbmdzLnhtbFBLAQIUAxQAAAAIAEZxjV0mbUHi6QAAAIMCAAAYAAAAAAAAAAAAAACAAVMDAAB4bC93b3Jrc2hlZXRzL3NoZWV0MS54bWxQSwUGAAAAAAUABQBOAQAAcgQAAAAA"

    func testNormalizeAndCanonical() {
        XCTAssertEqual(PlateNormalizer.normalize("7abc 123"), "7ABC123")
        XCTAssertEqual(PlateNormalizer.normalize("7ABC-123"), "7ABC123")
        XCTAssertEqual(PlateNormalizer.normalize(nil), "")
        XCTAssertEqual(PlateNormalizer.canonical("8ABC1O0"), PlateNormalizer.canonical("BABCI00"))
        XCTAssertTrue(PlateNormalizer.looksLikePlate("8ABC123"))
        XCTAssertFalse(PlateNormalizer.looksLikePlate("white ford f150 pickup truck"))
        XCTAssertFalse(PlateNormalizer.looksLikePlate("ABCDEF"))
    }

    func testCsvParsing() {
        let t = SpreadsheetReader.readDelimited("Plate,Notes\r\n8ABC123,\"two, lines\nhere\"\r\n7XYZ999,\"say \"\"hi\"\"\"\r\n")
        XCTAssertEqual(t.rows.count, 3)
        XCTAssertEqual(t.cell(1, 1), "two, lines\nhere")
        XCTAssertEqual(t.cell(2, 1), "say \"hi\"")
    }

    func testDelimiterGuess() {
        XCTAssertEqual(SpreadsheetReader.readDelimited("Plate;Make\n8ABC123;Ford\n").cell(1, 1), "Ford")
        XCTAssertEqual(SpreadsheetReader.readDelimited("Plate\tMake\n8ABC123\tFord\n").cell(1, 1), "Ford")
    }

    func testColumnDetectionEnglishAndSpanish() {
        let en = SpreadsheetReader.readDelimited("Notes,Plate,Make,Color\nx,8ABC123,Ford,White\ny,7XYZ999,Toyota,Gray\n")
        let m = ColumnDetector.detect(en)
        XCTAssertEqual(m.plate, 1); XCTAssertTrue(m.hasHeader); XCTAssertEqual(m.make, 2); XCTAssertEqual(m.color, 3)
        let es = SpreadsheetReader.readDelimited("Matr\u{00ED}cula,Marca,Estado\n8ABC123,Ford,CA\n7XYZ999,Toyota,AZ\n")
        let m2 = ColumnDetector.detect(es)
        XCTAssertEqual(m2.plate, 0); XCTAssertEqual(m2.make, 1); XCTAssertEqual(m2.state, 2)
    }

    func testHeaderlessSheet() {
        let t = SpreadsheetReader.readDelimited("8ABC123,Ford\n7XYZ999,Toyota\n6ABC555,Honda\n")
        let m = ColumnDetector.detect(t)
        XCTAssertEqual(m.plate, 0); XCTAssertFalse(m.hasHeader)
    }

    func testDatesAreNotPlates() {
        let t = SpreadsheetReader.readDelimited("Date,Plate\n2026-01-02,8ABC123\n2026-02-03,7XYZ999\n")
        XCTAssertEqual(ColumnDetector.detect(t).plate, 1)
    }

    func list(_ csv: String, name: String = "A") throws -> Watchlist {
        let t = SpreadsheetReader.readDelimited(csv)
        return try Watchlist.from(t, mapping: ColumnDetector.detect(t), listName: name)
    }

    func testWatchlistAndDedupe() throws {
        let w = try list("Plate,Make\n8ABC123,Ford\n8abc-123,Dodge\nX,Kia\n7XYZ999,Toyota\n")
        XCTAssertEqual(w.size, 2)
        XCTAssertEqual(w.skipped, 1)
        XCTAssertEqual(w.entries[0].make, "Ford")
    }

    func testCombineAndDiff() throws {
        let a = try list("Plate\n8ABC123\n7XYZ999\n", name: "A")
        let b = try list("Plate\n7XYZ999\n6ABC555\n", name: "B")
        let c = Watchlist.combine([a, b])
        XCTAssertEqual(c.size, 3)
        XCTAssertEqual(c.entries.first { $0.plate == "7XYZ999" }?.listName, "A, B")
        let d = Watchlist.diff(older: a, newer: b)
        XCTAssertEqual(d.added, 1); XCTAssertEqual(d.removed, 1)
    }

    func testMatchStrengths() throws {
        let w = try list("Plate\n8ABC123\n7XYZ999\n")
        let m = PlateMatcher(list: w, allowNear: true)
        XCTAssertEqual(m.match("8abc 123")?.strength, .exact)
        XCTAssertEqual(m.match("BABC1Z3")?.strength, .confusable)      // 8->B, 2->Z folds
        XCTAssertEqual(m.match("8ABC12")?.strength, .near)             // dropped character
        XCTAssertEqual(m.match("8ABCX123")?.strength, .near)           // extra character
        XCTAssertNil(m.match("1QWE456"))
        XCTAssertNil(m.match("A"))
        let strict = PlateMatcher(list: w, allowNear: false)
        XCTAssertNil(strict.match("8ABC12"))
    }

    func testTrackerAlertRules() throws {
        let w = try list("Plate\n8ABC123\n")
        let m = PlateMatcher(list: w, allowNear: true)
        let tr = SightingTracker()
        let exact = m.match("8ABC123")!
        XCTAssertTrue(tr.offer(exact, ocrConfidence: 0.99, nowMillis: 0))
        XCTAssertFalse(tr.offer(exact, ocrConfidence: 0.99, nowMillis: 1000))   // cooldown
        let tr2 = SightingTracker()
        XCTAssertFalse(tr2.offer(exact, ocrConfidence: 0.7, nowMillis: 0))
        XCTAssertFalse(tr2.offer(exact, ocrConfidence: 0.7, nowMillis: 500))
        XCTAssertTrue(tr2.offer(exact, ocrConfidence: 0.7, nowMillis: 1000))
        let tr3 = SightingTracker()
        let near = m.match("8ABC12")!
        XCTAssertFalse(tr3.offer(near, ocrConfidence: 0.99, nowMillis: 0))
        XCTAssertFalse(tr3.offer(near, ocrConfidence: 0.99, nowMillis: 500))
        XCTAssertFalse(tr3.offer(near, ocrConfidence: 0.99, nowMillis: 1000))
        XCTAssertTrue(tr3.offer(near, ocrConfidence: 0.99, nowMillis: 1500))    // near needs one more read
    }

    func testLocationPolicy() {
        XCTAssertNil(LocationPolicy.none.apply(lat: 36.9741, lon: -122.0308))
        let a = LocationPolicy.area.apply(lat: 36.9741, lon: -122.0308)!
        XCTAssertEqual(a.0, 36.97, accuracy: 1e-9); XCTAssertEqual(a.1, -122.03, accuracy: 1e-9)
        XCTAssertEqual(LocationPolicy.exact.format(lat: 36.9741, lon: -122.0308), "36.97410, -122.03080")
    }

    func testReportText() throws {
        let w = try list("Plate,Make,Color,Notes\n8ABC123,Ford,White,seen twice\n", name: "Net A")
        let m = PlateMatcher(list: w, allowNear: true).match("BABC123")!
        let t = MatchReport.text(m, timeMillis: 0, policy: .area, lat: 36.9741, lon: -122.0308)
        XCTAssertTrue(t.contains("NEEDS VERIFICATION"))
        XCTAssertTrue(t.contains("Plate on list: 8ABC123"))
        XCTAssertTrue(t.contains("similar characters"))
        XCTAssertTrue(t.contains("List: Net A"))
        XCTAssertTrue(t.contains("Listed vehicle: White Ford"))
        XCTAssertTrue(t.contains("Area: 36.97, -122.03"))
        XCTAssertFalse(MatchReport.text(m, timeMillis: 0, policy: .none, lat: 1, lon: 2).contains("Area:"))
    }

    func testCsvExport() {
        let rows = [MatchLog.Row(timeMillis: 0, list: "Net, A", listedPlate: "8ABC123", matchType: "EXACT",
                                 area: "36.97, -122.03", vehicle: "=white \"Ford\"")]
        let csv = MatchLog.csv(rows)
        XCTAssertTrue(csv.hasPrefix("time_utc,list,listed_plate"))
        XCTAssertTrue(csv.contains("1970-01-01T00:00:00Z,\"Net, A\",8ABC123"))
        XCTAssertTrue(csv.contains("\"'=white \"\"Ford\"\"\""))
        XCTAssertTrue(csv.contains("listing_status,agents_observed"))
        XCTAssertTrue(csv.contains(",not noted"))
        let csv2 = MatchLog.csv([MatchLog.Row(timeMillis: 0, list: "N", listedPlate: "8ABC123", matchType: "EXACT",
                                              area: "", vehicle: "white Ford", listingStatus: "suspected", agentsObserved: true)])
        XCTAssertTrue(csv2.contains(",suspected,yes"))
    }

#if canImport(Compression)
    func testXlsx() throws {
        let data = Data(base64Encoded: CoreTests.xlsxBase64)!
        let t = try SpreadsheetReader.read(data, fileName: "list.xlsx")
        XCTAssertEqual(t.rows.count, 4)
        let m = ColumnDetector.detect(t)
        XCTAssertEqual(m.plate, 0); XCTAssertTrue(m.hasHeader)
        let w = try Watchlist.from(t, mapping: m, listName: "x")
        XCTAssertEqual(w.size, 3)
        XCTAssertEqual(w.entries[0].plate, "8ABC123")
        XCTAssertEqual(w.entries[0].make, "Ford")
        XCTAssertEqual(w.entries[2].plate, "TEST002")
    }
#endif
}
