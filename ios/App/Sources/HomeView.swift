import PhotosUI
import SilbatoCore
import SwiftUI
import UniformTypeIdentifiers

/// Home screen: load a spreadsheet, confirm which column holds plates, adjust settings, start scanning,
/// check photos, send pending matches to a verifier, or wipe everything.
struct HomeView: View {
    @StateObject private var model = HomeModel()
    @State private var showScan = false
    @State private var showFiles = false
    @State private var photoItems: [PhotosPickerItem] = []
    @State private var showReview = false
    @State private var showCSV = false
    @State private var showSend = false
    @State private var askClear = false
    @State private var confirmWipe = false
    @State private var manage: Store.ListInfo?

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Text(model.statusText).foregroundStyle(.secondary).padding(.bottom, 4)

                    action("Add a list (CSV or Excel)") { showFiles = true }
                    action(model.scanButtonTitle) { showScan = true }
                    PhotosPicker(selection: $photoItems, matching: .images, photoLibrary: .shared()) {
                        buttonLabel("Check photos against the list")
                    }

                    if !model.pending.isEmpty {
                        action("Send \(model.pending.count) pending match(es) to verifier") { showSend = true }
                        action("Export \(model.pending.count) match(es) as CSV") { showReview = true }
                    }

                    Text("Lists").font(.title3.bold()).padding(.top, 16)
                    if model.lists.isEmpty { Text("None yet.").foregroundStyle(.secondary) }
                    ForEach(model.lists) { info in listRow(info) }

                    NavigationLink { SettingsView() } label: { buttonLabel("Settings") }.padding(.top, 16)
                    Button(role: .destructive) { confirmWipe = true } label: {
                        Text("Wipe everything").frame(maxWidth: .infinity).padding(.vertical, 10)
                    }.buttonStyle(.bordered)

                    Text("Plates that are not on a list are never stored, logged or sent. This app has no network code.")
                        .font(.footnote).foregroundStyle(.secondary).padding(.top, 8)
                }
                .padding(20)
            }
            .navigationTitle("Silbato")
        }
        .overlay { if let b = model.busy { busyView(b) } }
        .fileImporter(isPresented: $showFiles, allowedContentTypes: [.item], allowsMultipleSelection: false) { model.openFile($0) }
        .onChange(of: photoItems) { items in
            model.checkPhotos(items)
            photoItems = []
        }
        .onChange(of: showScan) { _ in model.refresh() }
        .fullScreenCover(isPresented: $showScan) {
            ScanScreen { showScan = false }
                .ignoresSafeArea()
                .onAppear { AppDelegate.lock(.landscape) }
                .onDisappear { AppDelegate.lock(.allButUpsideDown) }
        }
        .sheet(item: $model.importing) { p in
            ImportSheet(draft: p, onAdd: { model.confirmImport($0) }, onCancel: { model.importing = nil })
        }
        .sheet(isPresented: $showReview) {
            ExportReview(matches: model.pending) { keys in
                model.saveObserved(keys)
                showReview = false
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { showCSV = true }
            } onCancel: { showReview = false }
        }
        .sheet(isPresented: $showCSV) {
            ActivityView(items: [model.csv()]) { completed in
                showCSV = false
                if completed { DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { askClear = true } }
            }
        }
        .sheet(isPresented: $showSend) { ActivityView(items: [model.pendingReports]) { _ in showSend = false } }
        .confirmationDialog("Exported. Clear these matches from the phone now?", isPresented: $askClear, titleVisibility: .visible) {
            Button("Clear", role: .destructive) { model.clearMatches() }
            Button("Keep", role: .cancel) {}
        }
        .confirmationDialog("Wipe every list and every pending match from this phone?", isPresented: $confirmWipe, titleVisibility: .visible) {
            Button("Wipe", role: .destructive) { model.wipe() }
            Button("Cancel", role: .cancel) {}
        }
        .confirmationDialog(manage?.name ?? "", isPresented: Binding(get: { manage != nil }, set: { if !$0 { manage = nil } }),
                            titleVisibility: .visible, presenting: manage) { info in
            ForEach(info.versions.filter { $0.n != info.current }.sorted { $0.n > $1.n }, id: \.n) { v in
                Button("Roll back to v\(v.n) (\(v.count) plates)") { model.rollback(info.id, v.n) }
            }
            Button("Delete this list", role: .destructive) { model.delete(info.id) }
            Button("Cancel", role: .cancel) {}
        }
        .alert("Silbato", isPresented: Binding(get: { model.message != nil }, set: { if !$0 { model.message = nil } })) {
            Button("OK") {}
        } message: { Text(model.message ?? "") }
    }

    private func listRow(_ info: Store.ListInfo) -> some View {
        let date = Date(timeIntervalSince1970: Double(info.versions.first { $0.n == info.current }?.at ?? 0) / 1000)
        return HStack(spacing: 12) {
            Toggle("", isOn: Binding(get: { info.active }, set: { model.setActive(info.id, $0) })).labelsHidden()
            VStack(alignment: .leading, spacing: 2) {
                Text(info.name).font(.body)
                Text("v\(info.current) · \(info.currentCount) plates · \(date.formatted(.dateTime.month().day()))")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            Spacer()
            Button("Manage") { manage = info }.buttonStyle(.bordered)
        }
    }

    private func action(_ title: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) { buttonLabel(title) }
    }

    private func buttonLabel(_ title: String) -> some View {
        Text(title).frame(maxWidth: .infinity).padding(.vertical, 12)
            .background(Color.accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: 10))
    }

    private func busyView(_ text: String) -> some View {
        ZStack {
            Color.black.opacity(0.4).ignoresSafeArea()
            VStack(spacing: 12) { ProgressView(); Text(text) }
                .padding(24).background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14))
        }
    }
}

// MARK: confirm the plate column before adding a list

struct ImportSheet: View {
    @State var draft: PendingImport
    let onAdd: (PendingImport) -> Void
    let onCancel: () -> Void

    private var columns: [String] {
        (0..<draft.table.columnCount).map { c in
            let head = draft.mapping.hasHeader ? draft.table.cell(0, c) : ""
            return head.isEmpty ? "Column \(c + 1)" : "\(head) (column \(c + 1))"
        }
    }

    private var samples: [String] {
        let start = draft.mapping.hasHeader ? 1 : 0
        guard draft.mapping.plate >= 0 else { return [] }
        return (start..<min(draft.table.rows.count, start + 5)).map { draft.table.cell($0, draft.mapping.plate) }
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("List name") { TextField("Name", text: $draft.name) }
                Section {
                    Picker("Plate column", selection: Binding(get: { draft.mapping.plate },
                                                              set: { draft.mapping = draft.mapping.withPlate($0) })) {
                        Text("Pick one").tag(-1)
                        ForEach(0..<columns.count, id: \.self) { Text(columns[$0]).tag($0) }
                    }
                    Toggle("First row is a header", isOn: Binding(get: { draft.mapping.hasHeader },
                                                                  set: { draft.mapping = draft.mapping.withHeader($0) }))
                } header: { Text("Which column holds the plates?") } footer: {
                    if draft.mapping.plate < 0 { Text("Silbato could not tell which column has plates. Pick it.") }
                    else if draft.mapping.confidence < 0.6 { Text("Not sure about this guess. Check the values below.") }
                }
                if !samples.isEmpty {
                    Section("First values in that column") { ForEach(samples, id: \.self) { Text($0) } }
                }
            }
            .navigationTitle("Add a list")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onCancel) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Add list") { onAdd(draft) }.disabled(draft.mapping.plate < 0)
                }
            }
        }
    }
}

// MARK: export review

/// A list can hold suspected vehicles as well as confirmed ones, so each match shows what the list says about
/// it, and the verifier ticks the ones where agents were actually observed. Ticks are saved on the phone and
/// go into the CSV as "agents_observed".
struct ExportReview: View {
    let matches: [Store.PendingMatch]
    @State private var observed: Set<String>
    let onExport: (Set<String>) -> Void
    let onCancel: () -> Void

    init(matches: [Store.PendingMatch], onExport: @escaping (Set<String>) -> Void, onCancel: @escaping () -> Void) {
        self.matches = matches
        _observed = State(initialValue: Set(matches.filter { $0.observed }.map { $0.id }))
        self.onExport = onExport; self.onCancel = onCancel
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(matches) { m in
                        Toggle(isOn: Binding(get: { observed.contains(m.id) },
                                             set: { if $0 { observed.insert(m.id) } else { observed.remove(m.id) } })) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("\(Date(timeIntervalSince1970: Double(m.timeMillis) / 1000).formatted(.dateTime.month().day().hour().minute())) · \(m.listedPlate)")
                                Text(m.listing.isEmpty ? "status not on list" : m.listing).font(.footnote).foregroundStyle(.secondary)
                                if !m.vehicle.isEmpty { Text(m.vehicle).font(.footnote).foregroundStyle(.secondary) }
                            }
                        }
                    }
                } header: { Text("Tick the ones where agents were observed") }
            }
            .navigationTitle("Review matches")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onCancel) }
                ToolbarItem(placement: .confirmationAction) { Button("Export") { onExport(observed) } }
            }
        }
    }
}

// MARK: share sheet

struct ActivityView: UIViewControllerRepresentable {
    let items: [Any]
    let onDone: (Bool) -> Void

    func makeUIViewController(context: Context) -> UIActivityViewController {
        let vc = UIActivityViewController(activityItems: items, applicationActivities: nil)
        vc.completionWithItemsHandler = { _, completed, _, _ in onDone(completed) }
        return vc
    }
    func updateUIViewController(_ vc: UIActivityViewController, context: Context) {}
}

// MARK: settings

struct SettingsView: View {
    @AppStorage(SettingKey.location) private var location = LocationPolicy.area.rawValue
    @AppStorage(SettingKey.destination) private var destination = AlertDestination.both.rawValue
    @AppStorage(SettingKey.near) private var near = true
    @AppStorage(SettingKey.boost) private var boost = true
    @AppStorage(SettingKey.simpleView) private var simpleView = true
    @AppStorage(SettingKey.retentionHours) private var retention = 24

    var body: some View {
        Form {
            Section("Alerts") {
                Picker("Alert goes to", selection: $destination) {
                    ForEach(AlertDestination.allCases, id: \.rawValue) { Text($0.label).tag($0.rawValue) }
                }
            }
            Section("Location on a confirmed match") {
                Picker("Location", selection: $location) {
                    Text("None").tag(LocationPolicy.none.rawValue)
                    Text("Area (about 1 km)").tag(LocationPolicy.area.rawValue)
                    Text("Exact").tag(LocationPolicy.exact.rawValue)
                }
            }
            Section("Reading") {
                Toggle("Near matches (one character off)", isOn: $near)
                Toggle("Boost contrast", isOn: $boost)
                Toggle("Simple view while scanning", isOn: $simpleView)
            }
            Section {
                Picker("Delete confirmed matches after", selection: $retention) {
                    ForEach([1, 6, 24, 72], id: \.self) { Text("\($0) hour\($0 == 1 ? "" : "s")").tag($0) }
                }
            } footer: {
                Text("Plates that are not on a list are never stored, logged or sent. That is not a setting.")
            }
        }
        .navigationTitle("Settings")
    }
}
