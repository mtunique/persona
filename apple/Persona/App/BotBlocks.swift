import Foundation
import Observation
import PersonaWire

/// What one row of the personal Agents says of a bot, as far as blocking goes.
nonisolated struct BotWord: Hashable, Sendable {
    let row: BotRowID
    /// Nil on a row that names no bot: it stands for itself, whatever its title.
    let bot: BotAddress?
    let blocked: Bool
    /// The row has no `bot` at all. One registered by hand has it only while its bot is blocked, so this is how it says that
    /// the block is over; to every other row it means nothing.
    let plain: Bool
    /// The chats it names: the one a tap on it opens, and those that wait and can be opened here.
    let chats: Set<SessionKey>

    init(_ session: PersonalAgentSession, group: String) {
        let bot = session.botAddress(group: group)
        row = BotRowID(rawValue: session.id)
        self.bot = bot
        blocked = session.bot?.blocked == true
        plain = session.bot == nil
        let home = blocked ? nil : session.botChat(group: group)
        chats = Set((session.bot?.waiting ?? []).compactMap { bot?.key($0.sessionId) } + [home].compactMap(\.self))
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
            /// The row that names it.
            var row: BotRowID?
            /// What says that it is blocked: rows, and chats by their session or card. One of these can mean the folder of that
            /// chat alone, for a side chat may work elsewhere than its bot; a row registered by hand does not say which chat.
            var rows: Set<BotRowID> = []
            var told: Set<SessionKey> = []
            /// Its chats, while the whole bot is shut.
            var chats: Set<SessionKey> = []
            /// Its own row said after them that the bot is not: only chats of its are, and those wait in `Kept.chats`.
            var open = false

            var unsaid: Bool { rows.isEmpty && told.isEmpty }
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
                for row in bot.rows.union(bot.open ? [] : [bot.row].compactMap(\.self)) { out.insert(.row(row.rawValue, group: group)) }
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
    /// Reads one row by its id, also one that no list has loaded.
    @ObservationIgnored var readRow: (BotRowID, _ group: String) async -> Void = { _, _ in }

    @ObservationIgnored private var kept: [String: Kept] = [:]
    /// Which bot's each chat is, as far as any list, row or card has said, and each bot's row.
    @ObservationIgnored private var owners: [SessionKey: BotAddress] = [:]
    @ObservationIgnored private var rowOf: [BotAddress: BotRowID] = [:]
    /// The rows that have named a bot without a block, which only its own does.
    @ObservationIgnored private var own: [BotAddress: BotRowID] = [:]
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
    /// The rows the hub named and nothing has read since, by group, each with when it was named; and how many are being read.
    @ObservationIgnored private var named: [String: [BotRowID: Int]] = [:]
    @ObservationIgnored private var rowReads: [String: Int] = [:]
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
        for word in words { if let bot = word.bot { for chat in word.chats { owners[chat] = bot } } }
        edit(group) { kept in
            // The blocks first: two rows of one answer can tell of one bot, in any order.
            for word in words.filter(\.blocked) + words.filter({ !$0.blocked }) where isNews(.row(word.row, group: group), asked) {
                guard let bot = word.bot else {
                    if word.blocked { kept.rows[group, default: []].insert(word.row) } else { kept.rows[group]?.remove(word.row) }
                    guard word.plain else { continue }
                    let named = kept.bots.filter { $0.key.group == group && ($0.value.rows.contains(word.row) || $0.value.row == word.row) }.keys
                    for bot in named where isNews(.bot(bot), asked) {
                        kept.bots[bot]?.rows.remove(word.row)
                        if kept.bots[bot]?.rows.isEmpty == true { lift(bot, naming: [], asked: asked, in: &kept) } // else another says it still
                    }
                    continue
                }
                guard isNews(.bot(bot), asked) else { continue }
                if !word.blocked { own[bot] = word.row }
                rowOf[bot] = own[bot] ?? rowOf[bot] ?? word.row
                kept.rows[group]?.remove(word.row) // it stood for itself until it said whose it is
                if word.blocked {
                    block(bot, by: word.row, in: &kept)
                } else {
                    kept.bots[bot]?.rows.remove(word.row)
                    lift(bot, naming: word.chats, asked: asked, in: &kept)
                }
            }
        }
    }

    /// Whether an answer asked for at `asked` is newer than the last word on `subject`, and then notes it as the last.
    private func isNews(_ subject: Heard, _ asked: Int) -> Bool {
        guard asked >= heardAt[subject] ?? 0 else { return false }
        heardAt[subject] = asked
        return true
    }

    /// Session rows as the hub sent them just now, never the app's own copies.
    func hear(sessions: [Session], group: String) {
        let news = sessions.filter { $0.bot != nil || shuts(chat: $0.key) }
        guard !news.isEmpty else { return }
        for row in news { if let bot = BotAddress(row) { owners[row.key] = bot } }
        var unsure: BotAddress?
        edit(group) { kept in
            for row in news {
                let bot = BotAddress(row) ?? owners[row.key] // a hub that has just started gives no bot's id yet
                if row.isWithheld {
                    hold(row.key, of: bot, in: &kept)
                } else {
                    listedOpen([row.key], of: bot, in: &kept)
                    guard let bot, kept.bots[bot]?.open == false else { continue }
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
        edit(bot.group) { kept in listedOpen(chats.filter { asked > heardAt[.chat($0)] ?? 0 }, of: bot, in: &kept) }
    }

    /// The hub has these chats, and not as blocked.
    private func listedOpen(_ chats: [SessionKey], of bot: BotAddress?, in kept: inout Kept) {
        kept.chats.subtract(chats)
        guard let bot, var entry = kept.bots[bot] else { return }
        entry.told.subtract(chats)
        kept.bots[bot] = entry.open && entry.unsaid ? nil : entry
    }

    /// Rows kept from the last run: whose chats they are, and no word on a block.
    func know(sessions: [Session], group: String) {
        edit(group) { kept in
            for row in sessions {
                guard let bot = BotAddress(row) else { continue }
                owners[row.key] = bot
                if kept.bots[bot]?.open == false { kept.bots[bot]?.chats.insert(row.key) }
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

    /// The hub says that the rows `ids` changed; none named is all of them. While something of the group's is shut or a bot's
    /// chat is `open`, each is read by its id, for the word may be on a row that no list has loaded or that did not name the bot
    /// before (one registered by hand). Its answer tells whose it is, never its title.
    func rowsChanged(_ ids: [String], group: String, open: [SessionKey] = []) {
        let shut = subjects.filter { $0.group == group }
        let chats = open.compactMap { owners[$0] } + shut.compactMap { if case .chat(let key) = $0 { owners[key] } else { nil } }
        let mine = bots.union(chats).filter { $0.group == group }
        guard !mine.isEmpty || !shut.isEmpty else { return }
        guard ids.isEmpty else { return readRows(ids.map(BotRowID.init(rawValue:)), group: group) }
        if let bot = mine.first { readAgain(bot) }
        readRows(shut.compactMap { if case .row(let id, _) = $0 { BotRowID(rawValue: id) } else { nil } }, group: group)
    }

    /// Reads the rows by id, a few at a time. One that a list brought meanwhile is not read again. A row that is gone or cannot
    /// be read says nothing.
    private func readRows(_ rows: [BotRowID], group: String) {
        let now = ask()
        for row in rows { named[group, default: [:]][row] = now }
        while rowReads[group, default: 0] < min(4, named[group]?.count ?? 0) {
            rowReads[group, default: 0] += 1
            Task {
                while let (row, since) = named[group]?.popFirst() {
                    if heardAt[.row(row, group: group)] ?? 0 <= since { await readRow(row, group) }
                }
                rowReads[group, default: 1] -= 1
            }
        }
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

    /// The bots a whole read of the Bots page said nothing of. The row that named one is asked for by its id, for that page does
    /// not have every row; gone, it says nothing. Of a bot no row ever named, the list that has its chat is the last word.
    private func believeLists(of group: String, asked: Int) {
        let silent = doubted.filter { $0.group == group && heardAt[.bot($0)] ?? 0 < asked }
        guard !silent.isEmpty else { return }
        var rows: [BotRowID] = []
        edit(group) { kept in
            for bot in silent {
                guard let entry = kept.bots[bot] else { continue }
                let said = entry.rows.union([entry.row].compactMap(\.self))
                if said.isEmpty { lift(bot, naming: [], asked: asked, in: &kept) } else { rows += said }
            }
        }
        readRows(rows, group: group)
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
                if let bot { block(bot, by: row, in: &kept) } else { kept.rows[group, default: []].insert(row) }
            }
        case .card(let uid):
            if let key = card(uid)?.sessionKey { refuse(.chat(key)) }
        }
    }

    /// A session or a card of the bot's says it is blocked. Said the first time, it is newer than any read under way.
    private func hold(_ key: SessionKey, of bot: BotAddress?, in kept: inout Kept) {
        guard let bot else { kept.chats.insert(key); return }
        guard kept.bots[bot]?.told.contains(key) != true else { return }
        heardAt[.bot(bot)] = ask()
        shut(bot, in: &kept) { $0.told.insert(key) }
        readAgain(bot)
    }

    /// The row says it is blocked. One that said so before the bot's own row had the bot open says nothing new.
    private func block(_ bot: BotAddress, by row: BotRowID, in kept: inout Kept) {
        let known = kept.bots[bot]?.rows.contains(row) == true
        if known, kept.bots[bot]?.open == true { return }
        shut(bot, in: &kept) { $0.rows.insert(row) }
        if !known, own[bot] != row { readAgain(bot) }
    }

    /// Shuts the whole bot, whoever says it: when that may be of one chat alone, the bot's own row is read to tell (`readAgain`).
    private func shut(_ bot: BotAddress, in kept: inout Kept, saying: (inout Kept.Bot) -> Void) {
        doubted.remove(bot)
        var entry = kept.bots[bot] ?? Kept.Bot()
        saying(&entry)
        entry.open = false
        entry.row = rowOf[bot] ?? entry.row
        entry.chats.formUnion(owners.lazy.filter { $0.value == bot }.map(\.key))
        kept.bots[bot] = entry
        kept.chats.subtract(entry.chats)
    }

    /// The bot is not blocked. Its chats open as the hub's lists have them, and those its row names, which it does for none that
    /// is blocked; one they do not have waits until they do. So does one that said itself that it is, and every one while another
    /// row says that one of them is.
    private func lift(_ bot: BotAddress, naming chats: Set<SessionKey>, asked: Int, in kept: inout Kept) {
        doubted.remove(bot)
        let named = chats.filter { asked > heardAt[.chat($0)] ?? 0 }
        if var was = kept.bots[bot] {
            if !was.open { liftedAt[bot] = .now }
            was.told.subtract(named)
            kept.chats.formUnion(was.told)
            kept.chats.formUnion(was.rows.isEmpty ? was.chats.filter { !listed($0) } : was.chats)
            (was.open, was.chats) = (true, [])
            kept.bots[bot] = was.unsaid ? nil : was
        }
        kept.chats.subtract(named)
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
                for chat in known.chats.union(known.told) { owners[chat] = bot }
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
                nextBots.formUnion(kept.bots.lazy.filter { $0.key.group == group && !$0.value.open }.map(\.key))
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

    /// The cards withheld now, by `uid`: no request answers one. True when one of them was not before.
    @discardableResult func withheld(cards now: Set<String>) -> Bool {
        guard now != cards else { return false }
        defer { cards = now; shutRequests() }
        return !now.isSubset(of: cards)
    }

    private func shutRequests() { shut.all = subjects.union(cards.map(BotSubject.card)) }
}

extension BotBlocks: BotGate {
    nonisolated func shuts(_ subject: BotSubject) -> Bool { shut.contains(subject) }
    nonisolated func refused(_ subject: BotSubject) { Task { @MainActor in refuse(subject) } }
}
