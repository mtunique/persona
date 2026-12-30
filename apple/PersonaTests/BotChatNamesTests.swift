import Foundation
import Testing
@testable import Persona
import PersonaWire

/// A bot and which of its chats, wherever one is named (#50237): the chat's header, its cards in Agents and in the Inbox;
/// and a chat asked for by name opens itself, whichever one its page was switched to. The scheme runs in zh-Hans.
@MainActor struct BotChatNamesTests {
    private func session(title: String, bot: String?) throws -> Session {
        let bot = bot.map { #","bot":"# + $0 } ?? ""
        return try JSON.decoder.decode(Session.self, from: Data(#"{"machine_id":"studio","session_id":"s1","title":"\#(title)","cwd":"/home/example/.orca/bots/helper","status":"idle","agent":"grok","space_kind":"orca","space_id":"w","space_name":"helper-folder"\#(bot)}"#.utf8))
    }

    private func card(_ kind: String, title: String, bot: String?, ask: String = "Roll **back** first?") throws -> Interaction {
        let bot = bot.map { #","bot":"# + $0 } ?? ""
        let body = kind == "question" ? #""questions":[{"question":"\#(ask)","header":"h","options":[],"multi_select":false}]"# : #""tool_name":"Bash","summary":"rm *.log""#
        return try JSON.decoder.decode(Interaction.self, from: Data(#"{"id":"i1","machine_id":"studio","session_id":"s1","session_title":"\#(title)","kind":"\#(kind)","agent":"grok","agent_label":"Grok",\#(body)\#(bot)}"#.utf8))
    }

    private let home = #"{"id":"b-1","name":"Helper","home":true}"#, side = #"{"id":"b-1","name":"Helper"}"#

    @Test func aHeaderNamesTheBotAndWhichOfItsChats() throws {
        let branch = try session(title: "Blank sign-in page", bot: side)
        #expect(branch.botName == "Helper" && branch.botChatName == "Blank sign-in page")
        let parts = branch.chatSubtitleParts(machine: "Studio", tabShown: false, preferTab: false)
        #expect(parts.full == ["Blank sign-in page", "Studio"] && parts.short == ["Blank sign-in page"], "never the bot's own folder")
        #expect(try session(title: "Helper", bot: home).botChatName == "主聊天")
        for title in ["Helper", "Home"] {
            #expect(try session(title: title, bot: side).botChatName == "之前的主聊天", "a Home Chat that was replaced does not read as the current one")
        }
        #expect(try session(title: "", bot: side).botChatName == "新聊天")
        #expect(BotChatName.text(title: nil, home: false, bot: "Helper", closed: true) == "之前的主聊天", "closed with a question open, and without a name")
        #expect(BotChatName.text(title: "Paint", home: false, bot: "Helper", closed: true) == "Paint")
        let plain = try session(title: "Fix", bot: nil)
        #expect(plain.botName == nil && plain.botChatName == nil)
        #expect(plain.chatSubtitleParts(machine: "Studio", tabShown: false, preferTab: false).full == ["Studio", "helper-folder"])
    }

    @Test func aCardNamesTheBotThatAsksAndItsChat() throws {
        let question = try card("question", title: "Blank sign-in page", bot: side)
        #expect(question.title == "Helper 在问你", "not the agent it runs")
        #expect(question.placeLine(machine: "Studio") == "Blank sign-in page · Studio")
        #expect(question.botPlace == "在「Blank sign-in page」中提问")
        #expect(try card("permission", title: "Helper", bot: home).botPlace == "在「主聊天」中等你批准")
        let plain = try card("question", title: "Fix", bot: nil)
        #expect(plain.title.contains("Grok") && plain.botPlace == nil && plain.placeLine(machine: "Studio") == "Fix · Studio")
        for odd in ["3", "{}", "null", #""x""#] { #expect(try card("question", title: "Fix", bot: odd).bot == nil, "\(odd)") }
        #expect(try JSON.decoder.decode(Interaction.self, from: JSON.encoder.encode(question)).bot == question.bot)
    }

    // MARK: The chat asked for is the one that opens

    @Test func aChatAskedForByNameBringsItsPageBack() {
        let model = AppModel()
        let home = SessionKey(machineID: "studio", sessionID: "home"), side = SessionKey(machineID: "studio", sessionID: "side"), other = SessionKey(machineID: "studio", sessionID: "x")
        model.chatSwitched = [home: side]
        model.askedFor(other)
        model.askedFor(side)
        #expect(model.chatSwitched == [home: side], "asking for another chat leaves the page alone")
        model.askedFor(home)
        #expect(model.chatSwitched == [home: home])
        model.chatSwitched = [:]
        model.askedFor(home)
        #expect(model.chatSwitched.isEmpty, "nothing was switched")
        model.chatSwitched = [home: side]
        model.open(home)
        #expect(model.chatSwitched == [home: home] && model.openChat == home)
    }

    @Test func anInboxQuestionOpensTheVeryChatThatAsks() {
        let home = SessionKey(machineID: "studio", sessionID: "home")
        var steps: [String] = []
        InboxWaitingOpen.session(home, currentHub: "", push: { steps.append("push " + $0.key.sessionID) }, open: { steps.append("open") },
                                 asked: { steps.append("asked " + $0.sessionID) })
        #expect(steps == ["asked home", "push home"])
        steps = []
        InboxWaitingOpen.session(home, currentHub: "work", push: { _ in steps.append("push") }, open: { steps.append("open") }, asked: { _ in steps.append("asked") })
        #expect(steps == ["open"], "opening by itself asks for it")
    }

    @Test func theHeadingSaysWhatWaitsFirst() {
        #expect(AgentsPersonalHeading.spoken(count: 12, waiting: 0) == String(localized: "\(12) agents"))
        #expect(AgentsPersonalHeading.spoken(count: 12, waiting: 2) == StateName.count(.needsYou, 2) + ", " + String(localized: "\(12) agents"))
        #expect(AgentsPersonalHeading.spoken(count: nil, waiting: 1) == StateName.count(.needsYou, 1) && AgentsPersonalHeading.spoken(count: nil, waiting: 0).isEmpty)
    }
}
