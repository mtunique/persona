import Foundation
import Observation
import PersonaWire

/// What one Bots row says of its bot, as far as blocking goes.
nonisolated struct BotWord: Hashable, Sendable {
    let row: BotRowID
    /// Nil on a row that names no bot (one registered by hand): it stands for itself, whatever its title.
    let bot: BotAddress?
    let blocked: Bool
    /// The chat a tap on the row opens now, and every chat it names.
    let home: SessionKey?
    let chats: Set<SessionKey>

    init?(_ session: PersonalAgentSession, group: String) {
        guard let said = session.bot else { return nil }
        let bot = session.botAddress(group: group)
        row = BotRowID(rawValue: session.id)
        self.bot = bot
        blocked = said.blocked
        home = said.blocked ? nil : session.botChat(group: group)
        chats = Set(said.waiting.compactMap { bot?.key($0.sessionId) } + [home].compactMap(\.self))
    }
}

/// The bots whose folder is blocked on their computer (#50237), by the hub's word alone, and what that shuts: their chats and
/// rows are not read, opened, written to or answered here. Only that word opens them again, so a hub out of reach, a read
/// that fails and a restart of the app change nothing. Kept per account and by computer: a bot of the same id elsewhere is
/// another bot.
@MainActor @Observable final class BotBlocks {
    /// What an account keeps: ids only, never what a chat says.
    nonisolated struct Kept: Codable, Equatable, Sendable {
        struct Bot: Codable, Equatable, Sendable {
            var row: BotRowID?
            var chats: Set<SessionKey> = []
        }
        var bots: [BotAddress: Bot] = [:]
        var rows: [String: Set<BotRowID>] = [:] // by group: rows that name no bot
        /// Chats that wait for the hub to list them again, after a refusal or a block that was lifted.
        var chats: Set<SessionKey> = []

        var isEmpty: Bool { bots.isEmpty && rows.allSatisfy(\.value.isEmpty) && chats.isEmpty }

        func subjects(_ group: String) -> Set<BotSubject> {
            var out = Set(chats.lazy.filter { $0.group == group }.map(BotSubject.chat))
            for (address, bot) in bots where address.group == group {
                out.formUnion(bot.chats.map(BotSubject.chat))
                if let row = bot.row { out.insert(.row(row.rawValue, group: group)) }
            }
            for row in rows[group] ?? [] { out.insert(.row(row.rawValue, group: group)) }
            return out
        }
    }

    /// What the last word changed.
    struct Change: Equatable {
        var shut: Set<BotSubject> = []
        var opened: Set<BotSubject> = []
        /// Bots blocked now, or no longer: their cards change also where none of their chats is known.
        var blocked: Set<BotAddress> = []
        var unblocked: Set<BotAddress> = []

        var lifted: Bool { !opened.isEmpty || !unblocked.isEmpty }
        /// The groups something is open again in.
        var groups: Set<String> { Set(unblocked.map(\.group)).union(opened.compactMap(\.group)) }
    }

    private(set) var subjects: Set<BotSubject> = []
    private(set) var bots: Set<BotAddress> = []

    /// Whose word it is (`AppModel.phoneAccount(in:)`): nothing one account was told holds for another.
    @ObservationIgnored var account: (_ group: String) -> String? = { _ in nil }
    /// Whether the hub's lists have the chat now.
    @ObservationIgnored var listed: (SessionKey) -> Bool = { _ in false }
    @ObservationIgnored var changed: (Change) -> Void = { _ in }
    @ObservationIgnored var card: (_ uid: String) -> Interaction? = { _ in nil }
    /// Reads the Bots rows of the bot's group; whether all of them came.
    @ObservationIgnored var read: (BotAddress) async -> Bool = { _ in false }

    @ObservationIgnored private var kept: [String: Kept] = [:]
    /// Which bot's each chat is, as far as any list, row or card has said, and each bot's row.
    @ObservationIgnored private var owners: [SessionKey: BotAddress] = [:]
    @ObservationIgnored private var rowOf: [BotAddress: BotRowID] = [:]
    /// When the last word on a bot (or a row that names none) was asked for, and a chat last refused: a read asked before is
    /// old, whenever it lands.
    @ObservationIgnored private var heardAt: [Heard: Int] = [:]
    @ObservationIgnored private var clock = 0
    private enum Heard: Hashable { case bot(BotAddress), row(BotRowID, group: String), chat(SessionKey) }
    /// When a bot was last unblocked: a list of cards asked for before says nothing of it now.
    @ObservationIgnored private var liftedAt: [BotAddress: Date] = [:]
    /// Blocked bots of which a list had a chat since that is not said to be blocked.
    @ObservationIgnored private var doubted: Set<BotAddress> = []
    /// The groups whose rows are being read, and whether to read them once more after.
    @ObservationIgnored private var reading: [String: Bool] = [:]
    @ObservationIgnored private var cards: Set<String> = []
    @ObservationIgnored private let folder: URL?
    @ObservationIgnored private nonisolated let shut = ShutSubjects()

    init(folder: URL? = nil) { self.folder = folder }

    // MARK: What is shut

    func shuts(chat key: SessionKey) -> Bool { subjects.contains(.chat(key)) }
    func shuts(row id: String, group: String) -> Bool { subjects.contains(.row(id, group: group)) }
    func shuts(_ card: Interaction) -> Bool {
        card.isWithheld || shuts(chat: card.sessionKey) || address(of: card).map(bots.contains) == true
    }
    func owner(of key: SessionKey) -> BotAddress? { owners[key] }
    /// Whose chat an open page is on, also once its session has left the lists: that says nothing of a block, and only the
    /// bot's row can, for a subscription that is open just falls silent.
    func bot(of key: SessionKey, _ session: Session?) -> BotAddress? { BotAddress(session) ?? owners[key] }

    // MARK: What the hub says

    /// The mark a read takes before it leaves, for `hear(_:group:asked:)`.
    func ask() -> Int { clock += 1; return clock }

    func hear(_ words: [BotWord], group: String, asked: Int) {
        guard !words.isEmpty else { return }
        for word in words {
            guard let bot = word.bot else { continue }
            rowOf[bot] = word.row
            for chat in word.chats { owners[chat] = bot }
        }
        edit(group) { kept in
            for word in words {
                let heard = word.bot.map(Heard.bot) ?? .row(word.row, group: group)
                guard asked >= heardAt[heard] ?? 0 else { continue }
                heardAt[heard] = asked
                switch (word.bot, word.blocked) {
                case (let bot?, true): block(bot, in: &kept)
                case (let bot?, false): lift(bot, home: word.home, asked: asked, in: &kept)
                case (nil, true): kept.rows[group, default: []].insert(word.row)
                case (nil, false): kept.rows[group]?.remove(word.row)
                }
            }
        }
    }

    /// Session rows as the hub sent them just now, never the app's own copies.
    func hear(sessions: [Session], group: String) {
        let told = sessions.filter { $0.bot != nil || shuts(chat: $0.key) }
        guard !told.isEmpty else { return }
        for row in told { if let bot = BotAddress(row) { owners[row.key] = bot } }
        var unsure: BotAddress?
        edit(group) { kept in
            for row in told {
                let bot = BotAddress(row) ?? owners[row.key] // a hub that has just started gives no bot's id yet
                if row.isWithheld {
                    hold(row.key, of: bot, in: &kept)
                } else {
                    kept.chats.remove(row.key)
                    guard let bot, kept.bots[bot] != nil else { continue }
                    kept.bots[bot]?.chats.insert(row.key) // its bot's word stands until the bot's row says another
                    doubted.insert(bot)
                    unsure = bot
                }
            }
        }
        if let unsure { readAgain(unsure) }
    }

    /// The hub lists `chats` as the bot's, which it does for none that is blocked: a closed one stands in no other list.
    func hear(chats: [SessionKey], of bot: BotAddress, asked: Int) {
        guard asked >= heardAt[.bot(bot)] ?? 0 else { return }
        for chat in chats { owners[chat] = bot }
        edit(bot.group) { kept in kept.chats.subtract(chats.filter { asked > heardAt[.chat($0)] ?? 0 }) }
    }

    /// Rows kept from the last run: whose chats they are, and no word on a block.
    func know(sessions: [Session], group: String) {
        edit(group) { kept in
            for row in sessions {
                guard let bot = BotAddress(row) else { continue }
                owners[row.key] = bot
                if kept.bots[bot] != nil { kept.bots[bot]?.chats.insert(row.key) }
            }
        }
    }

    /// A card as the hub sent it, `askedAt` for one read in a list.
    func hear(_ card: Interaction, askedAt: Date? = nil) {
        guard card.bot != nil else { return }
        let bot = address(of: card)
        if let bot, !card.isSessionless { owners[card.sessionKey] = bot }
        if card.isWithheld {
            if let askedAt, let bot, let lifted = liftedAt[bot], askedAt < lifted { return }
            edit(card.group) { hold(card.sessionKey, of: bot, in: &$0) }
        } else if let bot, bots.contains(bot) {
            readAgain(bot)
        }
    }

    /// The Bots rows named by `ids` changed; none named is all of them. `open`: chats with a page that nothing else follows.
    func rowsChanged(_ ids: [String], group: String, open: [SessionKey] = []) {
        let waiting = subjects.compactMap { if case .chat(let key) = $0 { owners[key] } else { nil } } + open.compactMap { owners[$0] }
        let named = bots.union(waiting).first { bot in
            bot.group == group && (ids.isEmpty || rowOf[bot].map { ids.contains($0.rawValue) } != false)
        }
        if let named { readAgain(named) }
    }

    /// The group's hub answers again, for the account it has now: what it said of its bots may have changed meanwhile.
    func connected(_ group: String) {
        publish()
        rowsChanged([], group: group)
    }

    /// The hub refused the chat after its bot's row or a list had it open. Asking again tells no more: the next list does.
    func refusedLately(_ key: SessionKey) -> Bool { heardAt[.chat(key)] != nil }

    /// Asks for the rows once more, one read at a time, when something says that a block may be over.
    private func readAgain(_ bot: BotAddress) {
        guard reading[bot.group] == nil else { reading[bot.group] = true; return }
        reading[bot.group] = false
        Task {
            repeat {
                reading[bot.group] = false
                let asked = ask()
                if await read(bot) { believeLists(of: bot.group, asked: asked) }
            } while reading[bot.group] == true
            reading[bot.group] = nil
        }
    }

    /// A bot the user took off the Bots page has no row to say that the block is over. A list that has its chat says it then.
    private func believeLists(of group: String, asked: Int) {
        let silent = doubted.filter { $0.group == group && heardAt[.bot($0)] ?? 0 < asked }
        guard !silent.isEmpty else { return }
        edit(group) { kept in for bot in silent { lift(bot, home: nil, asked: asked, in: &kept) } }
    }

    /// The hub refused a request about `subject`. It says so of that chat or that row; the next list opens it.
    func refuse(_ subject: BotSubject) {
        switch subject {
        case .chat(let key):
            heardAt[.chat(key)] = ask()
            edit(key.group) { $0.chats.insert(key) }
        case .row(let id, let group):
            let row = BotRowID(rawValue: id), bot = rowOf.first { $0.key.group == group && $0.value == row }?.key
            heardAt[bot.map(Heard.bot) ?? .row(row, group: group)] = ask()
            edit(group) { kept in
                if let bot { block(bot, in: &kept) } else { kept.rows[group, default: []].insert(row) }
            }
        case .card(let uid):
            if let key = card(uid)?.sessionKey { refuse(.chat(key)) }
        }
    }

    /// A session or a card of the bot's says it is blocked, newer than any read under way.
    private func hold(_ key: SessionKey, of bot: BotAddress?, in kept: inout Kept) {
        guard let bot else { kept.chats.insert(key); return }
        heardAt[.bot(bot)] = ask()
        block(bot, in: &kept)
    }

    private func block(_ bot: BotAddress, in kept: inout Kept) {
        doubted.remove(bot)
        var entry = kept.bots[bot] ?? Kept.Bot()
        entry.row = rowOf[bot] ?? entry.row
        entry.chats.formUnion(owners.lazy.filter { $0.value == bot }.map(\.key))
        kept.bots[bot] = entry
        kept.chats.subtract(entry.chats)
    }

    /// The row says it is not blocked. Its chats open as the hub's lists have them; one they do not have waits until they do.
    private func lift(_ bot: BotAddress, home: SessionKey?, asked: Int, in kept: inout Kept) {
        doubted.remove(bot)
        if let was = kept.bots.removeValue(forKey: bot) {
            liftedAt[bot] = .now
            kept.chats.formUnion(was.chats.filter { !listed($0) })
        }
        if let home, asked > heardAt[.chat(home)] ?? 0 { kept.chats.remove(home) }
    }

    private func address(of card: Interaction) -> BotAddress? {
        card.bot.flatMap { BotAddress(group: card.group, machine: card.machineID, bot: $0.id) } ?? owners[card.sessionKey]
    }

    // MARK: Keeping it

    private static let file = "bot-blocks"

    /// Before anything saved is shown: a block known at the last quit holds from the first frame.
    func restore() {
        guard let saved = LocalStateStore.load(Self.file, as: [String: Kept].self, in: folder) else { return }
        for (account, was) in saved where kept[account] == nil {
            kept[account] = was
            for (bot, known) in was.bots {
                rowOf[bot] = known.row
                for chat in known.chats { owners[chat] = bot }
            }
        }
        publish()
    }

    private func edit(_ group: String, _ change: (inout Kept) -> Void) {
        let account = account(group) ?? ""
        let was = kept[account] ?? Kept()
        var now = was
        change(&now)
        guard now != was else { return }
        kept[account] = now.isEmpty ? nil : now
        LocalStateStore.saveIfChanged(Self.file, kept, in: folder)
        publish()
    }

    private func publish() {
        var nextSubjects = Set<BotSubject>(), nextBots = Set<BotAddress>()
        for (account, kept) in kept {
            let groups = Set(kept.bots.keys.map(\.group)).union(kept.rows.keys).union(kept.chats.map(\.group))
            for group in groups where (self.account(group) ?? "") == account {
                nextSubjects.formUnion(kept.subjects(group))
                nextBots.formUnion(kept.bots.keys.filter { $0.group == group })
            }
        }
        let change = Change(shut: nextSubjects.subtracting(subjects), opened: subjects.subtracting(nextSubjects),
                            blocked: nextBots.subtracting(bots), unblocked: bots.subtracting(nextBots))
        guard change != Change() else { return }
        subjects = nextSubjects
        bots = nextBots
        shutRequests() // before anything reacts: no request leaves in between
        for case .chat(let key) in change.opened { heardAt[.chat(key)] = nil }
        changed(change)
    }

    /// The cards withheld now, by `uid`: no request answers one.
    func withheld(cards now: Set<String>) {
        guard now != cards else { return }
        cards = now
        shutRequests()
    }

    private func shutRequests() { shut.all = subjects.union(cards.map(BotSubject.card)) }
}

extension BotBlocks: BotGate {
    nonisolated func shuts(_ subject: BotSubject) -> Bool { shut.contains(subject) }
    nonisolated func refused(_ subject: BotSubject) { Task { @MainActor in refuse(subject) } }
}
