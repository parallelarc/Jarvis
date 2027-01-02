import SwiftUI

struct Conversations: View {
    @Environment(Companion.self) private var model
    @Environment(\.words) private var words
    @State private var search = ""
    let configure: () -> Void

    private var entries: [Entry] {
        (model.mode == .sample ? Sample.entries(words) : model.records).filter { $0.matches(search, words: words) }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    HStack {
                        Text(words["chats"]).font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                        Spacer()
                        if model.mode == .sample { SampleBadge() }
                        if model.loadingHistory {
                            ProgressView().controlSize(.small).accessibilityLabel(words["history.loading"])
                        }
                    }
                    if model.mode == .setup {
                        Text(words["history.setup"]).foregroundStyle(Palette.secondary)
                        Button(words["setup.connect"], action: configure).buttonStyle(PrimaryAction())
                    } else {
                        history
                    }
                }
                .padding(20)
                .frame(maxWidth: 620)
                .frame(maxWidth: .infinity)
            }
            .background(Palette.canvas)
            .task { await model.history() }
            .refreshable { await model.history() }
            .navigationDestination(for: Entry.ID.self) { id in TurnDetail(id: id) }
        }
    }

    @ViewBuilder private var history: some View {
        HStack(spacing: 10) {
            Image(systemName: "magnifyingglass").accessibilityHidden(true)
            TextField(words["history.search"], text: $search).textFieldStyle(.plain)
                .autocorrectionDisabled().accessibilityLabel(words["history.search"])
            if !search.isEmpty {
                Button { search = "" } label: {
                    Image(systemName: "xmark.circle.fill").frame(minWidth: 36, minHeight: 44)
                }.buttonStyle(.plain).accessibilityLabel(words["history.clear"])
            }
        }
        .padding(.horizontal, 14).frame(minHeight: 46)
        .background(Palette.raised, in: RoundedRectangle(cornerRadius: 14))
        if let issue = model.historyError ?? model.lastCheck {
            Problem(issue: issue)
            if !model.records.isEmpty {
                Text(words["history.stale"]).font(.footnote).foregroundStyle(Palette.secondary)
            }
        }
        if model.mode != .sample {
            HStack {
                Text(words["history.limit"]).font(.footnote).foregroundStyle(Palette.secondary)
                Spacer()
                Button(words[model.historyError == nil ? "refresh" : "retry"]) {
                    Task { await model.history() }
                }.disabled(model.loadingHistory)
            }
        }
        let results = entries
        if results.isEmpty && !model.loadingHistory && model.historyError == nil {
            Text(words[search.isEmpty ? "history.empty" : "history.noResults"])
                .font(.body).foregroundStyle(Palette.secondary).padding(.vertical, 18)
        }
        LazyVStack(alignment: .leading, spacing: 12) {
            ForEach(results) { entry in
                NavigationLink(value: entry.id) { TurnRow(turn: entry.turn) }
                    .buttonStyle(.plain)
            }
        }
    }
}

private struct TurnRow: View {
    @Environment(\.words) private var words
    let turn: Turn
    var body: some View {
        VStack(alignment: .leading, spacing: 9) {
            HStack {
                if let date = turn.date {
                    Text(date, format: .dateTime.month().day().hour().minute())
                } else {
                    Text(words["question"]).foregroundStyle(Palette.accent)
                }
                if turn.recording != nil {
                    Image(systemName: "waveform").accessibilityLabel(words["recording"])
                }
                if !(turn.images ?? []).isEmpty {
                    Image(systemName: "photo").accessibilityLabel(words["image"])
                }
                Spacer()
                Image(systemName: "chevron.right").accessibilityHidden(true)
            }
            .font(.caption.weight(.medium)).foregroundStyle(Palette.secondary)
            Text(verbatim: turn.question.isEmpty ? words["question"] : turn.question)
                .font(.headline).lineLimit(2).multilineTextAlignment(.leading)
            Text(verbatim: turn.answer.isEmpty ? words["noAnswer"] : turn.answer)
                .font(.subheadline).lineLimit(3).lineSpacing(3)
                .foregroundStyle(Palette.secondary).multilineTextAlignment(.leading)
        }
        .panel().contentShape(Rectangle())
    }
}

struct TurnDetail: View {
    @Environment(Companion.self) private var model
    @Environment(\.words) private var words
    let id: Entry.ID
    private var selected: Turn? {
        (model.mode == .sample ? Sample.entries(words) : model.records)
            .first { $0.id == id }?.turn
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if model.mode == .sample { SampleBadge() }
                if let turn = selected {
                    if let date = turn.date {
                        Text(date, format: .dateTime.year().month().day().hour().minute())
                            .font(.subheadline).foregroundStyle(Palette.secondary)
                    }
                    Text(verbatim: turn.question.isEmpty ? words["question"] : turn.question)
                        .font(.title2.bold()).textSelection(.enabled)
                    if let source = turn.recording {
                        Attachment(source: source).id(source)
                    }
                    Divider()
                    Text(verbatim: "Codex").font(.headline).foregroundStyle(Palette.accent)
                    if turn.status == "failed" {
                        Text(words["history.failed"]).foregroundStyle(Palette.alert)
                    } else if turn.status == "interrupted" {
                        Text(words["history.interrupted"]).foregroundStyle(Palette.secondary)
                    }
                    Text(verbatim: turn.answer.isEmpty ? words["noAnswer"] : turn.answer)
                        .lineSpacing(6).textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
                    if let images = turn.images, !images.isEmpty {
                        ForEach(images.indices, id: \.self) { index in
                            if let source = images[index].resource {
                                Attachment(source: source, index: index + 1).id(source)
                            } else {
                                Problem(issue: .missingAsset)
                            }
                        }
                    }
                    if let tools = turn.tools, !tools.isEmpty {
                        Divider()
                        Text(words["history.tools"]).font(.footnote).foregroundStyle(Palette.secondary)
                        Text(verbatim: tools.map(words.tool).joined(separator: "  ·  ")).font(.caption)
                            .textSelection(.enabled)
                    }
                } else {
                    Text(words["history.notFound"])
                }
            }
            .padding(20)
            .frame(maxWidth: 620, alignment: .leading)
            .frame(maxWidth: .infinity)
        }
        .background(Palette.canvas)
        .navigationTitle(words["history.detail"])
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }
}
