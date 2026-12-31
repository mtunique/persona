import Foundation
import Testing
import PersonaWire
@testable import Persona

/// What the app does while a bot is blocked on its computer (#50237): it reads and sends nothing, keeps what the user wrote,
/// and after the block sends nothing by itself. Against a `FakeHub`, with made-up names.
@MainActor
@Suite(.serialized)
struct BotBlockedAppTests {
    private let folder = FileManager.default.temporaryDirectory.appending(path: "bot-blocked-\(UUID().uuidString)")
    private let key = SessionKey(machineID: "m", sessionID: "blocked-\(UUID().uuidString)")
    private var messages: String { "/api/v1/sessions/m/\(key.sessionID)/messages" }

    private func model(_ hub: FakeHub) throws -> AppModel {
        let model = AppModel(stateFolder: folder)
        model.forgetRestoredForTests()
        model.apiForTests = hub.client
        model.linksUpForTests = true
        model.landCompleteSessionList([try session()], group: "")
        return model
    }

    private func session() throws -> Session {
        let json = #"{"machine_id":"m","session_id":"\#(key.sessionID)","title":"Private plan","cwd":"/tmp/p","status":"idle","last_text":"the last words","bot":{"id":"b-1","name":"Helper"}}"#
        return try JSON.decoder.decode(Session.self, from: Data(json.utf8))
    }

    private func bot(_ model: AppModel, blocked: Bool) throws {
        let json = #"{"id":"bot_orca-example:one","source":"bot_orca-example","provider":"bot","sessionKey":"one","title":"Helper","canSend":false,"unreadCount":0,"rankTimeMs":1,"#
            + #""bot":{"botId":"b-1","machineId":"m","status":"idle""# + (blocked ? #","blocked":true"# : "") + "}}"
        let row = try JSON.decoder.decode(PersonalAgentSession.self, from: Data(json.utf8))
        model.botBlocks.hear([try #require(BotWord(row, group: ""))], group: "", asked: model.botBlocks.ask())
    }

    private func card() -> Interaction {
        var card = Interaction(id: "ix_1", machineID: "m", sessionID: key.sessionID, kind: .question,
                               questions: [Question(question: "Which color?", header: nil, multiSelect: false, options: [QuestionOption(label: "Blue")])])
        card.bot = SessionBot(id: "b-1", name: "Helper")
        return card
    }

    private func waiting(_ text: String, dispatched: Bool) -> PendingMessage {
        var message = PendingMessage(text: text, images: [])
        message.state = .waiting
        message.dispatched = dispatched
        return message
    }

    private static func refusal() -> APIError {
        APIError(status: 403, message: "", fields: ["code": BotBlocked.code, "delivered": "none"])
    }

    private func flushed(_ model: AppModel) async throws {
        model.flushOutbox()
        for _ in 0 ..< 300 where !model.flushingOutbox.isEmpty { try await Task.sleep(for: .milliseconds(10)) }
        try #require(model.flushingOutbox.isEmpty, "the pass did not end within 3 s")
    }

    @Test func whatWaitedIsNotSentDuringTheBlockNorAfterIt() async throws {
        let hub = FakeHub()
        hub.on("POST", messages, json: #"{"ok":true}"#)
        hub.on("GET", "/api/v1/interactions", json: #"{"interactions":[]}"#)
        let model = try model(hub)
        let new = waiting("Book the table", dispatched: false), tried = waiting("And ask about parking", dispatched: true)
        model.chat(key).pending = [new, tried]

        try bot(model, blocked: true)
        try await flushed(model)
        var pending = model.chat(key).pending
        #expect(pending.map(\.state) == [.failed, .failed])
        #expect(pending.map(\.id) == [new.id, tried.id])
        #expect(pending.map(\.mayHaveArrived) == [nil, true])
        #expect(!model.sendNow(key, text: "Another one"))
        #expect(model.unsentWords(key).map(\.state) == [.unsent, .unknown])

        try bot(model, blocked: false)
        #expect(!model.botBlocks.shuts(chat: key)) // the hub's list still has it
        try await flushed(model)
        pending = model.chat(key).pending
        #expect(pending.map(\.state) == [.failed, .failed])
        #expect(hub.sent("POST", messages).isEmpty)
    }

    @Test func aRefusedSendEndsAndAnEarlierUnknownOneStaysUnknown() async throws {
        let hub = FakeHub()
        var tries = 0
        hub.on("POST", messages) { _ in
            tries += 1
            if tries == 1 { throw URLError(.timedOut) }
            throw Self.refusal()
        }
        let model = try model(hub)
        let message = waiting("Book the table", dispatched: false)
        model.chat(key).pending = [message]
        try await flushed(model) // no answer: it waits
        #expect(model.chat(key).pending.first?.state == .waiting)
        try await flushed(model) // and is refused: nothing is known of the first
        let left = try #require(model.chat(key).pending.first)
        #expect(left.state == .failed && left.mayHaveArrived == true && left.id == message.id)
        #expect(model.botBlocks.shuts(chat: key))
        try await flushed(model)
        #expect(tries == 2)
    }

    @Test func aFirstTryThatIsRefusedWasNotSent() async throws {
        let hub = FakeHub()
        hub.on("POST", messages) { _ in throw Self.refusal() }
        let model = try model(hub)
        model.chat(key).pending = [waiting("Book the table", dispatched: false)]
        try await flushed(model)
        let left = try #require(model.chat(key).pending.first)
        #expect(left.state == .failed && left.mayHaveArrived == nil && left.failure == BotBlocked.words)
    }

    @Test func aRefusedAnswerLeavesTheCardWaitingAndIsNotSentAgain() async throws {
        let hub = FakeHub(), path = "/api/v1/interactions/ix_1/resolve"
        hub.on("POST", path) { _ in throw Self.refusal() }
        let model = try model(hub)
        model.replaceInteractions("", [card()])
        await model.resolve(card(), Resolution(answers: ["Which color?": "Blue"]))
        let left = try #require(model.pendingInteractions.first)
        #expect(left.uid == "ix_1" && left.isWithheld && left.questions == nil)
        #expect(model.answerProgress("ix_1") == nil)
        #expect(!model.canActOnCard(left))
        await model.resolve(card(), Resolution(answers: ["Which color?": "Blue"]))
        #expect(hub.sent("POST", path).count == 1)
    }

    @Test func aBlockedBotsCardsAndRowsSayNothingAndAreReadAnewAfterwards() async throws {
        let hub = FakeHub()
        let cards = try JSON.encoder.encode(["interactions": [card()]])
        hub.on("GET", "/api/v1/interactions") { _ in cards }
        let model = try model(hub)
        model.replaceInteractions("", [card()])
        try bot(model, blocked: true)
        #expect(model.latest(key)?.title == "Helper" && model.latest(key)?.lastText == nil)
        #expect(model.pendingInteractions.map(\.isWithheld) == [true])
        let shut = try #require(model.pendingInteractions.first)
        #expect(model.answerBlock(shut) == .botBlocked)
        model.handle(.sessions(machineID: "m", [try session()]), group: "") // told before the block reached the list
        model.applyPendingSessions()
        #expect(model.latest(key)?.lastText == nil)

        try bot(model, blocked: false)
        for _ in 0 ..< 200 where model.pendingInteractions.first?.isWithheld != false { try await Task.sleep(for: .milliseconds(10)) }
        #expect(model.pendingInteractions.first?.questions?.first?.question == "Which color?")
        model.handle(.sessions(machineID: "m", [try session()]), group: "")
        model.applyPendingSessions()
        #expect(model.latest(key)?.lastText == "the last words")
    }

    @Test func aBlockedChatIsNotSubscribedAndAnOpenOneIsLetGo() throws {
        let model = try model(FakeHub()), page = UUID()
        model.subscribe(key, by: page)
        #expect(model.isSubscribed(key))
        model.handle(.botBlocked(key), group: "")
        #expect(!model.isSubscribed(key))
        model.subscribe(key, by: page)
        #expect(!model.isSubscribed(key))
        model.handle(.sessions(machineID: "m", [try session()]), group: "")
        model.subscribe(key, by: page)
        #expect(model.isSubscribed(key))
    }

    /// Off the page: a 403 for a blocked bot is no lost pairing, and the words of a notification's Reply are kept.
    @Test func awayFromThePageItSaysOrcaAndKeepsTheWords() throws {
        #expect(IntentFailure.sentence(for: Self.refusal()) == BotBlocked.words)
        #expect(IntentFailure.sentence(for: APIError(status: 403, message: "")) != BotBlocked.words)
        let model = try model(FakeHub())
        model.keepAsDraft("Book the table", for: key)
        #expect(model.unsentWords(key).map(\.text) == ["Book the table"])
        model.keepAsDraft("And ask about parking", for: key)
        #expect(model.drafts[key] == "Book the table\nAnd ask about parking")
        #expect(NotificationActions.category(for: card().withheld()) == NotificationActions.inputCategory) // no buttons
        #expect(!NotificationActions.answerable("ix_1", action: NotificationActions.allow, among: [card().withheld()]))
    }

    @Test func aBlockedBotIsListedInBotsAlone() throws {
        var row = try session()
        row.bot = SessionBot(id: "b-1", name: "Helper", home: true)
        #expect(!BotHomeChats.omits(row, botsShown: true, listedChats: []))
        row.withhold()
        #expect(BotHomeChats.omits(row, botsShown: true, listedChats: []))
        #expect(!BotHomeChats.omits(row, botsShown: false, listedChats: []))
    }

    @Test func onlyTheHubsCodeEndsASubscription() throws {
        func event(_ code: String) -> ServerEvent? {
            ServerEvent.decode(Data(#"{"type":"session_error","machine_id":"m","session_id":"s","code":"\#(code)","error":"x","retryable":false}"#.utf8))
        }
        guard case .botBlocked(let key)? = event("bot_blocked")?.stamped("work") else { Issue.record("not read"); return }
        #expect(key == SessionKey(group: "work", machineID: "m", sessionID: "s"))
        #expect(event("forbidden") == nil)
    }
}
