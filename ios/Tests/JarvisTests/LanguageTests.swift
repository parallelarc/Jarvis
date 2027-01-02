import Foundation
import Testing
@testable import Jarvis

@Test func resourceParity() throws {
    let folder = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    func table(_ language: Language) throws -> [String: String] {
        let path = "Sources/Jarvis/Resources/\(language.rawValue).lproj/Localizable.strings"
        let contents = try Data(contentsOf: folder.appending(path: path))
        let parsed = try PropertyListSerialization.propertyList(from: contents, format: nil)
        return try #require(parsed as? [String: String])
    }
    let chinese = try table(.chinese)
    let english = try table(.english)
    #expect(Set(chinese.keys) == Set(english.keys))
    for (id, value) in english {
        #expect(!value.isEmpty && chinese[id]?.isEmpty == false)
        #expect(Words(.english)[id] == value)
        #expect(Words(.chinese)[id] == chinese[id])
        #expect(value.components(separatedBy: "%ld").count == chinese[id]?.components(separatedBy: "%ld").count)
    }
}

@Test func switchingLanguagesKeepsIdentityAndOriginalText() {
    let english = Words(.english, system: Locale(identifier: "zh_CN"))
    let chinese = Words(.system, system: Locale(identifier: "zh-Hans-CN"))
    #expect(Words(.system, system: Locale(identifier: "fr_FR")).language == .english)
    #expect(chinese.language == .chinese)
    #expect(english["chats"] == "Chats")
    #expect(chinese["chats"] == "对话")
    #expect(english.tool("终端命令") == "Terminal command")
    #expect(chinese.tool("glasses_get_photo") == "读取眼镜照片")
    #expect(chinese.tool("new_tool") == "new_tool")
    #expect(english.formatted("image.open", 5) == "View image 5")
    let en = Sample.entries(english)
    let zh = Sample.entries(chinese)
    #expect(zh.map(\.id) == en.map(\.id))
    #expect(zh.map(\.turn.answer) != en.map(\.turn.answer))
    let entry = zh[0]
    #expect(entry.matches("翻倍", words: english))
    #expect(entry.turn.answer == zh[0].turn.answer)
}
