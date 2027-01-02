import SwiftUI

struct Home: View {
    @Environment(Companion.self) private var model
    @Environment(\.words) private var words
    let configure: () -> Void
    let openHistory: () -> Void

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                HStack {
                    Text(verbatim: "Jarvis").font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Spacer()
                    if model.mode == .sample {
                        SampleBadge()
                    } else if model.mode != .setup {
                        Button { Task { await model.refresh() } } label: {
                            Image(systemName: "arrow.clockwise").frame(width: 44, height: 44)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(words["refresh"])
                        .disabled(model.checking)
                    }
                }
                GlassesArt(connected: model.snapshot?.device.connected == true)
                    .frame(maxWidth: .infinity)
                if model.mode == .setup {
                    onboarding
                } else {
                    connection
                    if let device = model.snapshot?.device { readings(device) }
                    if model.mode == .sample {
                        Text(words["demoNote"]).font(.footnote).foregroundStyle(Palette.secondary)
                    } else if let checkedAt = model.checkedAt {
                        HStack {
                            Text(words["lastUpdate"])
                            Text(checkedAt, style: .time)
                        }.font(.footnote).foregroundStyle(Palette.secondary)
                    }
                    Button(words["history.open"], action: openHistory).buttonStyle(PrimaryAction())
                }
            }
            .padding(20)
            .frame(maxWidth: 620)
            .frame(maxWidth: .infinity)
        }
        .background(Palette.canvas)
        .refreshable { await model.refresh() }
    }

    private var onboarding: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(words["setup.title"]).font(.title2.bold())
            Text(words["setup.body"]).foregroundStyle(Palette.secondary)
            if let issue = model.lastCheck { Problem(issue: issue) }
            Button(words["setup.connect"], action: configure).buttonStyle(PrimaryAction())
            Button(words["demo.start"]) { model.showSample() }
                .buttonStyle(.plain).foregroundStyle(Palette.accent)
                .frame(maxWidth: .infinity, minHeight: 44)
        }
    }

    private var connection: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Image(systemName: "network")
                    .foregroundStyle(model.lastCheck != nil ? Palette.alert : Palette.accent)
                Text(words["connector"]).font(.headline)
                Spacer()
                if model.checking {
                    ProgressView().controlSize(.small).accessibilityLabel(words["checking"])
                }
            }
            if let issue = model.lastCheck {
                Problem(issue: issue)
                Button(words["retry"]) { Task { await model.refresh() } }
                    .disabled(model.checking)
            } else if let status = model.snapshot {
                Text(words["activity." + status.activity]).font(.title2.weight(.semibold))
            } else {
                Text(words["checking"])
            }
            if case .connected(let host) = model.mode {
                Text(verbatim: host.absoluteString).privacySensitive()
                    .font(.footnote.monospaced()).foregroundStyle(Palette.secondary)
                    .textSelection(.enabled)
            }
        }.panel()
    }

    private func readings(_ device: Device) -> some View {
        VStack(spacing: 16) {
            Reading(icon: "iphone", label: words["relay"],
                    value: words[device.phoneConnected ? "device.connected" : "device.disconnected"])
            Divider()
            Reading(icon: "eyeglasses", label: words["glasses"], value: words["device." + device.wearing])
            if let percent = device.percent(device.battery) {
                Reading(icon: "battery.75percent", label: words["glasses.battery"],
                        value: percent.formatted(.percent.scale(1).locale(words.locale)))
            }
            if let percent = device.percent(device.caseBattery) {
                Reading(icon: "battery.100percent", label: words["case.battery"],
                        value: percent.formatted(.percent.scale(1).locale(words.locale)))
            }
            if let timestamp = device.updatedAt, timestamp > 0 {
                Reading(icon: "clock", label: words["device.update"],
                        value: Date(timeIntervalSince1970: timestamp)
                            .formatted(.dateTime.month().day().hour().minute().locale(words.locale)))
            }
        }.panel()
    }
}
