import Foundation
import ImageIO
import PhotosUI
import SilbatoCore
import SwiftUI

/// A spreadsheet that has been read but not yet added: the user confirms the plate column and list name first.
struct PendingImport: Identifiable {
    let id = UUID()
    var name: String
    let data: Data
    let table: SilbatoCore.Table
    var mapping: ColumnMapping
}

/// Everything the home screen shows and does. Lists and matches live in `Store`; this is the glue.
@MainActor
final class HomeModel: ObservableObject {
    let store = Store()
    let settings = Settings()

    @Published var lists: [Store.ListInfo] = []
    @Published var pending: [Store.PendingMatch] = []
    @Published var activeCount: Int? = nil     // plates on the turned-on lists, nil when none is on
    @Published var message: String? = nil       // shown as an alert
    @Published var importing: PendingImport? = nil
    @Published var busy: String? = nil          // progress text while photos are checked

    init() { refresh() }

    func refresh() {
        lists = store.lists()
        pending = store.pendingMatches(retentionHours: settings.retentionHours)
        activeCount = store.loadWatchlist()?.size
    }

    var statusText: String {
        if lists.isEmpty {
            return "No list loaded. You can run a test scan, which counts plates but can't match anything. To scan for real, add a spreadsheet."
        }
        let on = lists.filter { $0.active }.count
        guard let n = activeCount else { return "\(lists.count) list(s), none turned on. Test scan only until you turn one on." }
        return "\(n) plates active from \(on) of \(lists.count) list(s)."
    }

    var scanButtonTitle: String { activeCount == nil ? "Test scan (no list loaded)" : "Start scanning" }

    // MARK: lists

    func openFile(_ result: Result<[URL], Error>) {
        do {
            guard let url = try result.get().first else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let data = try Data(contentsOf: url)
            let table = try SpreadsheetReader.read(data, fileName: url.lastPathComponent)
            if table.isEmpty { message = "That file has no rows."; return }
            let name = url.deletingPathExtension().lastPathComponent
            importing = PendingImport(name: name.isEmpty ? "List" : name, data: data, table: table,
                                      mapping: ColumnDetector.detect(table))
        } catch {
            message = "Couldn't read that file: \(error.localizedDescription)"
        }
    }

    func confirmImport(_ p: PendingImport) {
        do {
            let r = try store.importList(name: p.name, source: p.data, mapping: p.mapping, table: p.table)
            let skipped = r.skipped > 0 ? " (\(r.skipped) rows skipped)" : ""
            message = r.newVersionOfExisting
                ? "\(r.info.name) is now v\(r.info.current): \(r.added) added, \(r.removed) removed\(skipped)"
                : "\(r.info.name) added: \(r.total) plates\(skipped)"
        } catch {
            message = "Couldn't add the list: \(error.localizedDescription)"
        }
        importing = nil
        refresh()
    }

    func setActive(_ id: String, _ on: Bool) { store.setActive(id, on); refresh() }
    func rollback(_ id: String, _ version: Int) { store.rollback(id, to: version); refresh() }
    func delete(_ id: String) { store.deleteList(id); refresh() }
    func wipe() { store.wipeAll(); refresh(); message = "Wiped" }

    // MARK: matches

    /// Report text for every pending match, ready for the share sheet.
    var pendingReports: String { pending.map { $0.report }.joined(separator: "\n---\n") }

    func csv() -> String {
        MatchLog.csv(pending.map {
            MatchLog.Row(timeMillis: $0.timeMillis, list: $0.list, listedPlate: $0.listedPlate, matchType: $0.matchType,
                         area: $0.area, vehicle: $0.vehicle, listingStatus: $0.listing, agentsObserved: $0.observed)
        })
    }

    func saveObserved(_ keys: Set<String>) { store.setObserved(keys); refresh() }
    func clearMatches() { store.clearMatches(); refresh() }

    // MARK: photo batch

    /// Checks a batch of photos against the turned-on lists. Same fixed rule as live scanning: a plate that is
    /// not on the list is read, counted, and forgotten. Photos are never copied or kept; matches go to the
    /// pending queue as text (no location) for a human to verify.
    func checkPhotos(_ items: [PhotosPickerItem]) {
        guard !items.isEmpty else { return }
        busy = "Loading plate models..."
        let list = store.loadWatchlist()
        let near = settings.nearMatching
        let boost = settings.boost
        let store = self.store
        Task.detached(priority: .userInitiated) { [weak self] in
            var photos = 0, unreadable = 0, platesRead = 0
            var matched: [String: Store.PendingMatch] = [:]
            var summary: String
            do {
                let reader = try PlateReader()
                reader.boost = boost
                let matcher = list.map { PlateMatcher(list: $0, allowNear: near) }
                for (i, item) in items.enumerated() {
                    await MainActor.run { self?.busy = "Photo \(i + 1) of \(items.count)" }
                    guard let data = try? await item.loadTransferable(type: Data.self), let img = HomeModel.decodePhoto(data) else {
                        unreadable += 1; continue
                    }
                    photos += 1
                    for box in (try? reader.detectBoxes(img)) ?? [] {
                        guard let read = try? reader.readBox(img, box), !read.text.isEmpty, read.confidence >= 0.7 else { continue }
                        platesRead += 1
                        // Non-matching reads end here. Nothing about them is kept.
                        guard let m = matcher?.match(read.text), matched[m.entry.plate] == nil else { continue }
                        let now = Int64(Date().timeIntervalSince1970 * 1000)
                        let report = "Source: uploaded photo\n" + MatchReport.text(m, timeMillis: now, policy: .none, lat: nil, lon: nil)
                        matched[m.entry.plate] = Store.PendingMatch(timeMillis: now, plate: m.entry.plate, report: report,
                            list: m.entry.listName, listedPlate: m.entry.rawPlate, matchType: m.strength.rawValue,
                            area: "", vehicle: m.entry.describe(), listing: m.entry.confirmed)
                    }
                }
                matched.values.forEach { store.addMatch($0) }
                let where_ = list == nil
                    ? "\nNo list is turned on, so nothing could be matched."
                    : "\n\(matched.count) on the list. \(matched.isEmpty ? "" : "Waiting to export or send to your verifier.")"
                summary = "\(photos) photo(s) checked\(unreadable > 0 ? " (\(unreadable) could not be opened)" : "").\n\(platesRead) plate(s) read.\(where_)"
            } catch {
                summary = "Stopped: \(error.localizedDescription)"
            }
            let text = summary
            await MainActor.run { self?.busy = nil; self?.message = text; self?.refresh() }
        }
    }

    /// Opens a photo upright and no larger than about 3200 px on its long side.
    nonisolated static func decodePhoto(_ data: Data) -> CGImage? {
        guard let src = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        var longSide = 3200
        if let props = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any],
           let w = props[kCGImagePropertyPixelWidth] as? Int, let h = props[kCGImagePropertyPixelHeight] as? Int {
            longSide = min(3200, max(w, h))
        }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,   // applies the photo's rotation
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: longSide,
        ]
        return CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary)
    }
}
