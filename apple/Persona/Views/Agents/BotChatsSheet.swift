import PersonaWire
import SwiftUI

// What a bot's chat shows of the bot (#50237): the sheet that switches between its chats and starts one, the notice that
// its Home Chat moved on, and its avatar in the header; and, on the Bots page, the questions under a bot's row.

/// The page's own state for its bot, one reference on `ChatView` (`MainPagesStackTests`).
@MainActor @Observable final class BotChatsUI {
    var showsChats = false
}

/// Behind a chat's page: follows its bot while the page is in front, remembers its Home Chat, comes back to the chat the
/// page was opened with when that one is asked for by name, and presents the sheet. Nothing here draws, so a push about
/// the session draws this view again and not the page.
struct BotChatWatcher: View {
    @Environment(AppModel.self) private var model
    let key: SessionKey
    /// The chat the page was opened with (`ChatView.opened`).
    let opened: SessionKey
    let ui: BotChatsUI
    let open: (SessionKey) -> Void

    private struct Shown: Hashable { var key: SessionKey; var bot: BotAddress?; var home: Bool }

    var body: some View {
        let session = model.session(key)
        let bot = BotAddress(session)
        Color.clear
            .accessibilityHidden(true)
            .tabActiveTask(id: bot) {
                guard let bot, let api = model.api(bot.group) else { return }
                await BotDirectory.shared.follow(bot, api: api)
            }
            .task { await BotHomes.shared.load() }
            .onChange(of: Shown(key: key, bot: bot, home: session?.isBotHome == true), initial: true) { _, now in
                if now.home, let bot = now.bot { BotHomes.shared.opened(now.key, of: bot) }
            }
            .onChange(of: model.chatSwitched[opened]) { _, asked in
                if asked == opened, key != opened { open(opened) }
            }
            .sheet(isPresented: Binding(get: { ui.showsChats && bot != nil }, set: { ui.showsChats = $0 })) {
                if let bot {
                    BotChatsSheet(bot: bot, name: session?.botName ?? "", current: key, ui: ui, open: open)
                }
            }
    }
}

/// ⋯'s way to the bot's chats, there once the layout shows it and the server lists them.
struct BotChatsMenuItem: View {
    @Environment(AppModel.self) private var model
    let key: SessionKey
    let ui: BotChatsUI

    var body: some View {
        if BotDirectory.shared.target(BotAddress(model.session(key))) != nil {
            Button { ui.showsChats = true } label: { Label("Bot Chats", systemImage: Theme.Icon.agentChat).lineLimit(1) }
                .accessibilityIdentifier("chat-bot-chats")
        }
    }
}

/// The avatar in a chat's header: the bot's own, as its row has it, else the coding Agent's.
struct ChatHeaderAvatar: View {
    let session: Session
    let side: CGFloat

    var body: some View {
        if let row = BotDirectory.shared.row(BotAddress(session)) {
            PersonalAgentAvatar(session: row, size: side, surface: Theme.pageBackground)
        } else {
            CodingAgentAvatar(session: session, side: side, ringColor: Theme.pageBackground, decorative: true)
        }
    }
}

/// Over the composer of a chat that was its bot's Home Chat until the bot got a new one. The page stays where it is, with
/// its draft, until the user goes to the new one.
struct BotHomeNotice: View {
    @Environment(AppModel.self) private var model
    let key: SessionKey
    let open: (SessionKey) -> Void

    var body: some View {
        if let session = model.session(key), let bot = BotAddress(session),
           BotHomes.shared.moved(key, of: bot, home: session.isBotHome) {
            NoticeBanner(text: String(localized: "\(session.botName ?? String(localized: "Bot")) has a new Home Chat. What you write here stays in this chat."),
                         tone: .neutral, symbol: Theme.Icon.personalAgents, dismiss: { BotHomes.shared.stay(bot) }) {
                if let home = home(of: bot) {
                    Button("Go to Home Chat") {
                        Haptics.tap()
                        open(home)
                    }
                    .accessibilityIdentifier("bot-home-moved.open")
                }
            }
            .accessibilityIdentifier("bot-home-moved")
        }
    }

    /// The new one, by the sessions, else by the bot's row; nil until either has it.
    private func home(of bot: BotAddress) -> SessionKey? {
        let listed = (model.sessionsByMachine[key.machineRef] ?? []).first { $0.isBotHome && $0.bot?.id == bot.bot.rawValue }?.key
        let found = listed ?? BotDirectory.shared.row(bot)?.botChat(group: bot.group)
        return found == key ? nil : found
    }
}

/// One bot's chats: its Home Chat, the others, and folded its automatic runs and closed chats; at the foot, a new one.
struct BotChatsSheet: View {
    @Environment(AppModel.self) private var model
    let bot: BotAddress
    let name: String
    let current: SessionKey
    let ui: BotChatsUI
    let open: (SessionKey) -> Void
    @State private var chats = BotChatsModel()
    @State private var showsAutomatic = false
    @State private var showsClosed = false

    /// What makes the list worth reading again while it is open: another Home Chat, or a question come or gone.
    private struct Trigger: Hashable { var target: BotChatTarget?; var home: String?; var waiting: [BotWaiting] }

    var body: some View {
        let row = BotDirectory.shared.row(bot)
        let target = BotDirectory.shared.target(bot)
        NavigationStack {
            List {
                if let failure = chats.failure {
                    Section {
                        NoticeBanner(text: String(localized: "Couldn't refresh the chats: \(failure)"), tone: .danger) {
                            Button("Try Again") { reload(target) }.accessibilityIdentifier("bot-chats.reload")
                        }
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                    }
                }
                if let sections = chats.sections {
                    list(sections, waiting: row?.bot?.waiting ?? [])
                }
            }
            .themedPage()
            .overlay { if chats.sections == nil, chats.loading { ProgressView() } }
            .refreshable { await load(target) }
            .safeAreaInset(edge: .bottom, spacing: Theme.Space.flush) { if chats.canStart { newChat } }
            .navigationTitle(String(localized: "\(name)'s Chats"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { SheetClose { ui.showsChats = false } }
        }
        .task(id: Trigger(target: target, home: row?.bot?.sessionId, waiting: row?.bot?.waiting ?? [])) {
            await load(target)
            // A chat that has just opened on the computer is not in Persona's lists yet: look again a few times.
            for _ in 0 ..< 5 where chats.hasUnlisted {
                try? await Task.sleep(for: .seconds(3))
                guard !Task.isCancelled else { return }
                await load(target)
            }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }

    @ViewBuilder private func list(_ sections: BotChatList.Sections, waiting: [BotWaiting]) -> some View {
        if chats.isEmpty {
            Text("No chats yet [Bot Chats]").foregroundStyle(.secondary)
        }
        if !sections.home.isEmpty {
            Section { ForEach(sections.home) { row($0, waiting: waiting) } }
        }
        if !sections.other.isEmpty {
            Section("Other Chats [Bot Chats]") { ForEach(sections.other) { row($0, waiting: waiting) } }
        }
        folded(sections.automatic, title: String(localized: "Automatic Runs (\(sections.automatic.count)) [Bot Chats]"), waiting: waiting,
               id: "bot-chats.automatic", open: $showsAutomatic)
        folded(sections.closed, title: String(localized: "Closed (\(sections.closed.count)) [Bot Chats]"), waiting: waiting,
               id: "bot-chats.closed", open: $showsClosed)
    }

    @ViewBuilder private func folded(_ rows: [BotChat], title: String, waiting: [BotWaiting], id: String, open: Binding<Bool>) -> some View {
        if !rows.isEmpty {
            Section {
                DisclosureSection(isExpanded: open) {
                    ForEach(rows) { row($0, waiting: waiting) }
                } label: {
                    Text(title).lineLimit(1).accessibilityIdentifier(id)
                }
            }
        }
    }

    private func row(_ chat: BotChat, waiting: [BotWaiting]) -> some View {
        let key = bot.key(chat.sessionId)
        return Button {
            pick(chat)
        } label: {
            BotChatRow(chat: chat, name: BotChatName.text(title: chat.title, home: chat.home, bot: name),
                       asks: waiting.filter { $0.sessionId != nil && $0.sessionId == chat.sessionId },
                       current: key == current, opening: chats.work == .opening(chat.id))
        }
        .buttonStyle(.plain)
        .disabled(!chat.way.works || chats.work != nil)
        .accessibilityAddTraits(key == current ? .isSelected : [])
        .accessibilityIdentifier("bot-chat")
    }

    private var newChat: some View {
        VStack(alignment: .leading, spacing: Theme.Space.s) {
            if let failure = chats.workFailure {
                Text(failure).font(Theme.Font.caption).foregroundStyle(Theme.danger).fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("bot-chats.failure")
            }
            if chats.earlier == .unconfirmed, chats.work == nil {
                Text("The last new chat wasn't confirmed. Trying again won't start a second one.")
                    .font(Theme.Font.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            Button(action: start) {
                HStack(spacing: Theme.Space.s) {
                    if chats.work == .starting { ProgressView().controlSize(.small) }
                    Text(startTitle).lineLimit(1)
                }
                .frame(maxWidth: .infinity)
            }
            .themedButton(prominent: true)
            .disabled(chats.work != nil)
            .accessibilityIdentifier("bot-chats.new")
        }
        .padding(.horizontal, Theme.Space.l)
        .padding(.vertical, Theme.Space.m)
        .background(Theme.groupedPage)
    }

    private var startTitle: String {
        switch chats.earlier {
        case .unconfirmed: String(localized: "Try Again")
        case .unresolved: String(localized: "Start Another Chat")
        case nil: String(localized: "New Chat [Bot Chats]")
        }
    }

    private func load(_ target: BotChatTarget?) async {
        guard let target, let api = model.api(bot.group) else { return }
        await chats.load(target, api: api)
    }

    private func reload(_ target: BotChatTarget?) {
        Haptics.tap()
        Task { await load(target) }
    }

    private func pick(_ chat: BotChat) {
        guard let api = model.api(bot.group) else { return }
        Haptics.tap()
        Task { go(await chats.open(chat, api: api)) }
    }

    private func start() {
        guard let api = model.api(bot.group) else { return }
        Haptics.tap()
        Task { go(await chats.start(api: api)) }
    }

    /// Only while the sheet still stands: closed meanwhile, the chat is there to open later and takes nobody away.
    private func go(_ next: SessionKey?) {
        guard let next, ui.showsChats else { return }
        ui.showsChats = false
        if next != current { open(next) }
    }
}

/// A chat in the sheet: its name, the questions that wait in it, and when it was last active.
private struct BotChatRow: View {
    let chat: BotChat
    let name: String
    let asks: [BotWaiting]
    let current: Bool
    let opening: Bool

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: Theme.Space.m) {
            VStack(alignment: .leading, spacing: Theme.Space.xxs) {
                Text(name).font(Theme.Font.body).foregroundStyle(chat.way.works ? Color.primary : Color.secondary).lineLimit(1)
                ForEach(asks) { ask in
                    HStack(spacing: Theme.Space.xs) {
                        StatusDot(state: .needsYou, size: Theme.Size.dotXS).accessibilityHidden(true)
                        Text(ask.ask ?? StateName.needsYou.text).lineLimit(1)
                    }
                    .font(Theme.Font.label).foregroundStyle(.secondary)
                }
                if !chat.way.works {
                    Text(chat.way == .unlisted ? String(localized: "Not in Persona yet") : String(localized: "Open it in Orca"))
                        .font(Theme.Font.label).foregroundStyle(.secondary).lineLimit(1)
                }
            }
            Spacer(minLength: Theme.Space.s)
            if opening {
                ProgressView().controlSize(.small)
            } else if chat.lastActiveMs > 0 {
                Text(Date(timeIntervalSince1970: Double(chat.lastActiveMs) / 1000), format: .relative(presentation: .named))
                    .font(Theme.Font.label).foregroundStyle(.secondary).lineLimit(1)
            }
            if current { ThemedIcon(Theme.Icon.done).font(Theme.Font.labelStrong).foregroundStyle(Theme.accent).accessibilityHidden(true) }
        }
        .contentShape(.rect)
        .accessibilityElement(children: .combine)
    }
}

/// A question under its bot's row on the Bots page: what it asks and in which chat. A tap opens that chat, where the
/// question's card is; one Persona cannot open says where it is answered instead.
struct BotQuestionRow: View {
    let question: BotWaiting
    let bot: PersonalAgentSession

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: Theme.Space.s) {
            ThemedIcon(Theme.Icon.question).font(Theme.Font.label).foregroundStyle(StatusPalette.needsYou.text)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Theme.Space.xxs) {
                Text(question.ask ?? StateName.needsYou.text).font(Theme.Font.secondary).foregroundStyle(Color.primary).lineLimit(2)
                Text(place).font(Theme.Font.label).foregroundStyle(.secondary).lineLimit(2)
            }
        }
        .padding(.leading, Theme.Size.well + Theme.Space.m) // under the bot's name
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(.rect)
        .accessibilityElement(children: .combine)
    }

    private var place: String {
        let home = question.sessionId != nil && question.sessionId?.rawValue == bot.bot?.sessionId
        let name = BotChatName.text(title: question.chatTitle, home: home, bot: bot.title)
        // An approval asks nothing in words: only its chat is said.
        let chat = question.ask == nil ? name : String(localized: "Question in \(name)")
        guard question.terminalOnly || question.sessionId == nil else { return chat }
        return chat + " · " + String(localized: "Answer it in Orca")
    }
}
