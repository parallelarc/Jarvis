import SwiftUI

enum Palette {
    static let canvas = Color(rgb: 0x04060A)
    static let surface = Color(rgb: 0x0D121A)
    static let raised = Color(rgb: 0x141C27)
    static let accent = Color(rgb: 0x29D8FF)
    static let ink = Color(rgb: 0xF3F8FF)
    static let secondary = Color(rgb: 0xA4B8CE)
    static let edge = Color(rgb: 0x64D2FF).opacity(0.14)
    static let alert = Color(rgb: 0xFF886D)
}

extension Color {
    fileprivate init(rgb value: Int) {
        self.init(red: Double(value >> 16) / 255, green: Double(value >> 8 & 255) / 255,
                  blue: Double(value & 255) / 255)
    }
}

extension View {
    func panel() -> some View {
        padding(18)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Palette.surface, in: RoundedRectangle(cornerRadius: 22))
    }

    func jarvisStyle() -> some View {
        self.tint(Palette.accent)
            .foregroundStyle(Palette.ink)
            .preferredColorScheme(.dark)
    }
}

struct PrimaryAction: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.headline)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 16)
            .frame(maxWidth: .infinity, minHeight: 50)
            .foregroundStyle(Palette.canvas)
            .background(Palette.accent, in: RoundedRectangle(cornerRadius: 16))
            .opacity(!enabled ? 0.45 : (configuration.isPressed ? 0.8 : 1))
    }
}

struct SampleBadge: View {
    @Environment(\.words) private var words
    var body: some View {
        Label(words["demo"], systemImage: "play.square")
            .font(.caption.weight(.semibold))
            .foregroundStyle(Palette.accent)
            .padding(.horizontal, 10).padding(.vertical, 6)
            .background(Palette.accent.opacity(0.12), in: Capsule())
    }
}

struct Reading: View {
    let icon: String
    let label: String
    let value: String
    var body: some View {
        HStack(spacing: 10) {
            Label(label, systemImage: icon).font(.subheadline).foregroundStyle(Palette.secondary)
            Spacer(minLength: 4)
            Text(verbatim: value).font(.subheadline.weight(.medium)).multilineTextAlignment(.trailing)
        }
        .accessibilityElement(children: .combine)
    }
}

struct Problem: View {
    @Environment(\.words) private var words
    let issue: ConnectorError
    var body: some View {
        Label(words[issue], systemImage: "exclamationmark.triangle")
            .font(.callout).foregroundStyle(Palette.alert).fixedSize(horizontal: false, vertical: true)
    }
}

/// A lightweight schematic. No device model, camera content or remote image is loaded here.
struct GlassesArt: View {
    let connected: Bool

    var body: some View {
        Canvas { context, size in
            let unit = min(size.width / 330, size.height / 148)
            context.translateBy(x: (size.width - 330 * unit) / 2, y: (size.height - 148 * unit) / 2)
            context.scaleBy(x: unit, y: unit)
            let light = connected ? Palette.accent : Palette.secondary
            let shell: GraphicsContext.Shading = .linearGradient(
                Gradient(colors: [Color(rgb: 0x536C83), Color(rgb: 0x1B3146), Color(rgb: 0x091422)]),
                startPoint: CGPoint(x: 160, y: 32), endPoint: CGPoint(x: 160, y: 114))
            let lensFill: GraphicsContext.Shading = .linearGradient(
                Gradient(colors: [light.opacity(0.19), Color(rgb: 0x14273B), Palette.canvas]),
                startPoint: CGPoint(x: 65, y: 28), endPoint: CGPoint(x: 101, y: 122))
            // The bridge is behind both rims. Reflect the left side to keep the optics symmetric.
            let bridge = Path { p in
                p.move(to: .init(x: 141, y: 61))
                p.addQuadCurve(to: .init(x: 189, y: 61), control: .init(x: 165, y: 44))
            }
            context.stroke(bridge, with: shell, lineWidth: 14)
            for side in 0...1 {
                var c = context
                if side == 1 {
                    c.translateBy(x: 330, y: 0)
                    c.scaleBy(x: -1, y: 1)
                }
                let frame = Path { p in
                    p.move(to: .init(x: 15, y: 40))
                    p.addCurve(to: .init(x: 143, y: 44), control1: .init(x: 42, y: 32),
                               control2: .init(x: 113, y: 32))
                    p.addQuadCurve(to: .init(x: 149, y: 66), control: .init(x: 154, y: 48))
                    p.addCurve(to: .init(x: 105, y: 119), control1: .init(x: 141, y: 101),
                               control2: .init(x: 138, y: 116))
                    p.addCurve(to: .init(x: 34, y: 100), control1: .init(x: 70, y: 122),
                               control2: .init(x: 42, y: 119))
                    p.addCurve(to: .init(x: 15, y: 40), control1: .init(x: 25, y: 79),
                               control2: .init(x: 28, y: 65))
                    p.closeSubpath()
                }
                c.fill(frame, with: lensFill)
                c.stroke(frame, with: shell, style: StrokeStyle(lineWidth: 11, lineJoin: .round))
                c.stroke(frame, with: .color(light.opacity(0.34)), lineWidth: 0.9)
                let housing = CGRect(x: 6, y: 34, width: 33, height: 26)
                c.fill(Path(roundedRect: housing, cornerRadius: 8), with: shell)
                let camera = Path(ellipseIn: CGRect(x: 13, y: 39, width: 15, height: 15))
                c.fill(camera, with: .color(Palette.canvas))
                c.stroke(camera, with: .color(light.opacity(0.48)), lineWidth: 1.3)
                c.fill(Path(ellipseIn: CGRect(x: 17, y: 42, width: 4, height: 4)), with: .color(light))
            }
        }
        .aspectRatio(330 / 148, contentMode: .fit)
        .frame(maxWidth: 390)
        .background(EllipticalGradient(colors: [Palette.accent.opacity(0.12), .clear],
                                       center: .center, startRadiusFraction: 0, endRadiusFraction: 0.5))
        .accessibilityHidden(true)
    }
}
