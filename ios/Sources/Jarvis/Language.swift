import Foundation
import SwiftUI

enum Language: String, CaseIterable, Sendable {
    case system
    case chinese = "zh-Hans"
    case english = "en"

    func resolved(in locale: Locale) -> Language {
        if self != .system { return self }
        return locale.language.languageCode?.identifier == "zh" ? .chinese : .english
    }
}

struct Words: Sendable {
    static var resources: Bundle {
        #if SWIFT_PACKAGE
        .module
        #else
        .main
        #endif
    }

    let language: Language
    let locale: Locale
    private let bundle: Bundle

    init(_ preferred: Language, system: Locale = .autoupdatingCurrent) {
        language = preferred.resolved(in: system)
        locale = preferred == .system ? system : Locale(identifier: language.rawValue)
        let localized = Self.resources.path(forResource: language.rawValue, ofType: "lproj")
            ?? Self.resources.path(forResource: language.rawValue.lowercased(), ofType: "lproj")
        bundle = localized.flatMap(Bundle.init(path:)) ?? Self.resources
    }

    subscript(_ key: String) -> String {
        bundle.localizedString(forKey: key, value: nil, table: nil)
    }

    subscript(_ error: ConnectorError) -> String {
        self["error." + error.rawValue]
    }

    func tool(_ name: String) -> String {
        bundle.localizedString(forKey: "tool." + name, value: name, table: nil)
    }

    func formatted(_ key: String, _ args: CVarArg...) -> String {
        String(format: self[key], locale: locale, arguments: args)
    }
}

private struct WordsKey: EnvironmentKey {
    static let defaultValue = Words(.system)
}

extension EnvironmentValues {
    var words: Words {
        get { self[WordsKey.self] }
        set { self[WordsKey.self] = newValue }
    }
}
