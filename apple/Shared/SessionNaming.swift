import Foundation

extension Session {
    /// The live herdr tab label for an Agent in herdr or Herdr App (matches server `Session.HerdrTabName`,
    /// web `herdrTabName`, and Android `Session.herdrTabName`): nil for assistant chats, sessions without a
    /// tab/slot association, non-herdr hosts, or blank labels.
    nonisolated var herdrTabName: String? {
        guard !assistant else { return nil }
        let hasSlot = !(slotID?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        let hasTab = !(tabID?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        guard hasSlot || hasTab else { return nil }
        let rawSpaceKind = spaceKind?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let rawHost = host?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let kind: String? = !rawSpaceKind.isEmpty ? rawSpaceKind : (!rawHost.isEmpty ? rawHost : hostKind)
        if let kind, kind != "herdr" && kind != "herdr-core" { return nil }
        let label = slotName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return label.isEmpty ? nil : label
    }

    /// The primary herdr tab name when `preferTab` is enabled.
    /// When `preferTab` is false, returns nil so default-off rendering remains unchanged (#13899).
    nonisolated func displayTabName(preferTab: Bool) -> String? {
        preferTab ? herdrTabName : nil
    }

    /// Main session name: uses the herdr tab name when `preferTab` is enabled and available, else `displayTitle`.
    nonisolated func displayTitle(preferTab: Bool) -> String {
        displayTabName(preferTab: preferTab) ?? displayTitle
    }

    /// Secondary CLI session title when `preferTab` promotes the herdr tab name to the main title and the CLI title
    /// differs (web `sessionTitleDetail`). Nil when `preferTab` is false, no herdr tab name applies, or titles match.
    nonisolated func displayTitleDetail(preferTab: Bool) -> String? {
        guard let tab = displayTabName(preferTab: preferTab) else { return nil }
        let cli = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cli.isEmpty, cli != tab else { return nil }
        return cli
    }

    /// Whether the Rename dialog merges into a single "Name" field (web `RenameDialog` with `use_herdr_tab_name` on).
    nonisolated func usesUnifiedHerdrRename(preferTab: Bool) -> Bool {
        preferTab && herdrTabName != nil
    }

    /// Place components for `ChatView.devSubtitle` (full line and narrow fallback), moving the CLI session title to the
    /// detail line and suppressing duplicate tab labels when `preferTab` promotes the herdr tab name (#13899).
    nonisolated func chatSubtitleParts(machine: String, tabShown: Bool, preferTab: Bool) -> (full: [String], short: [String]) {
        // A bot's chat (#50237): the title is the bot's name, so the line says which of its chats this is. Its folder is the
        // bot's own and tells nobody anything.
        if let chat = botChatName {
            let computer = machine.isEmpty ? [] : [machine]
            return ([chat] + computer, [chat])
        }
        let primaryTab = displayTabName(preferTab: preferTab)
        let detail = displayTitleDetail(preferTab: preferTab)
        let hideTab = tabShown || primaryTab != nil
        let place = [spaceName, hideTab ? nil : slotLabel].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " › ")
        let full = [detail, machine, place].compactMap { $0 }.filter { !$0.isEmpty }
        let short = [detail, place.isEmpty ? machine : place].compactMap { $0 }.filter { !$0.isEmpty }
        return (full, short)
    }

    /// Main row title in full-window Agent search (`AssistantFullSearch`).
    nonisolated func fullSearchTitle(preferTab: Bool) -> String {
        displayTabName(preferTab: preferTab) ?? (title.isEmpty ? URL(fileURLWithPath: cwd).lastPathComponent : title)
    }

    /// Secondary row detail in full-window Agent search (`AssistantFullSearch`), prepending a differing CLI title when
    /// `preferTab` promotes the herdr tab name.
    nonisolated func fullSearchSubtitle(stateLabel: String, machine: String?, preferTab: Bool) -> String {
        [displayTitleDetail(preferTab: preferTab), stateLabel, machine]
            .compactMap { $0 }
            .filter { !$0.isEmpty }
            .joined(separator: " · ")
    }
}

/// Which of a bot's chats one is, said beside the bot's name wherever a chat or a question of its is shown (#50237).
nonisolated enum BotChatName {
    /// "Home Chat" for the bot's open Home Chat, else the chat's own title; a new one has none yet. One that was Home until
    /// the bot got another keeps Orca's "Home" or the bot's name as its title, which would read as the current one, or has
    /// none. `closed`: a question waits in it though it is closed, which only a former Home Chat's does.
    static func text(title: String?, home: Bool, bot: String, closed: Bool = false) -> String {
        if home { return String(localized: "Home Chat") }
        let own = (title ?? "").split(whereSeparator: \.isWhitespace).joined(separator: " ")
        if own.isEmpty, !closed { return String(localized: "New Chat [Bot Chat Name]") }
        return own.isEmpty || own == bot || own == "Home" ? String(localized: "Earlier Home Chat") : own
    }
}

extension Session {
    /// The name of the bot whose chat this is; nil for every other session.
    nonisolated var botName: String? { bot.flatMap { $0.name.isEmpty ? nil : $0.name } }

    /// Which of its bot's chats this is; nil for every other session.
    nonisolated var botChatName: String? {
        guard let bot, let name = botName else { return nil }
        return BotChatName.text(title: title, home: bot.home, bot: name)
    }
}

extension Interaction {
    /// The bot that asks; nil on every other card and from an older hub.
    nonisolated var botName: String? { bot.flatMap { $0.name.isEmpty ? nil : $0.name } }

    /// Which of the bot's chats asks.
    nonisolated var botChatName: String? {
        guard let bot, let name = botName else { return nil }
        return BotChatName.text(title: sessionTitle, home: bot.home, bot: name)
    }

    /// "Question in Paint", under a bot's question or approval in a list.
    nonisolated var botPlace: String? {
        guard let chat = botChatName else { return nil }
        return kind == .permission || kind == .plan ? String(localized: "Approval in \(chat)") : String(localized: "Question in \(chat)")
    }
}
