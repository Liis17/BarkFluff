/** Mobile list/chat history and keyboard-safe viewport sizing. Exposes BF.mobileNavigation. */
(function () {
    'use strict';

    window.BF = window.BF || {};

    var deps;
    var app;
    var backButton;
    var chatHeader;
    var activeChatId = null;
    var initialChatId = null;
    var pendingVisible = false;
    var breakpoint = 768;

    function isMobile() {
        return deps.window.innerWidth <= breakpoint;
    }

    function currentUrl(chatId) {
        var url = new URL(deps.window.location.href);
        url.searchParams.delete('call');
        if (chatId == null) url.searchParams.delete('chat');
        else url.searchParams.set('chat', String(chatId));
        return url.pathname + url.search + url.hash;
    }

    function state(kind, chatId) {
        var value = Object.assign({}, deps.window.history.state || {});
        value.bfMobileNavigation = true;
        value.kind = kind;
        if (kind === 'chat') value.chatId = String(chatId);
        else delete value.chatId;
        return value;
    }

    function setLayout(chatId) {
        if (!isMobile()) {
            app.classList.remove('mobile-show-list', 'mobile-show-chat');
            return;
        }
        if (chatId == null && pendingVisible) {
            app.classList.remove('mobile-show-list');
            app.classList.add('mobile-show-chat');
            if (chatHeader) chatHeader.classList.add('deep-link-pending');
            return;
        }
        var hasChat = chatId != null;
        app.classList.toggle('mobile-show-chat', hasChat);
        app.classList.toggle('mobile-show-list', !hasChat);
    }

    function syncUrl(chatId) {
        var kind = chatId == null ? 'list' : 'chat';
        deps.window.history.replaceState(state(kind, chatId), '', currentUrl(chatId));
    }

    function openChat(chatId, options) {
        var id = String(chatId);
        options = options || {};
        clearPending();
        activeChatId = id;
        if (!options.fromHistory) {
            var nextState = state('chat', id);
            if (isMobile() && deps.window.history.state && deps.window.history.state.kind === 'chat') {
                deps.window.history.replaceState(nextState, '', currentUrl(id));
            } else if (isMobile()) {
                deps.window.history.pushState(nextState, '', currentUrl(id));
            } else {
                deps.window.history.replaceState(nextState, '', currentUrl(id));
            }
        }
        setLayout(id);
    }

    function showChat() {
        setLayout(activeChatId == null ? deps.getCurrentChatId() : activeChatId);
    }

    function showPending() {
        if (!isMobile()) return;
        pendingVisible = true;
        setLayout(null);
    }

    function clearPending() {
        var wasPending = pendingVisible;
        pendingVisible = false;
        if (chatHeader) chatHeader.classList.remove('deep-link-pending');
        if (wasPending && activeChatId == null && deps.getCurrentChatId() == null) setLayout(null);
    }

    function showList() {
        if (deps.cancelPendingOpen) deps.cancelPendingOpen();
        clearPending();
        setLayout(null);
    }

    function closeToList() {
        if (isMobile() && deps.window.history.state && deps.window.history.state.kind === 'chat') {
            deps.window.history.back();
            setLayout(null);
            return;
        }
        if (deps.cancelPendingOpen) deps.cancelPendingOpen();
        activeChatId = null;
        clearPending();
        syncUrl(null);
        setLayout(null);
    }

    function onPopState(event) {
        if (!isMobile()) return;
        if (deps.cancelPendingOpen) deps.cancelPendingOpen();
        var next = event && event.state ? event.state : deps.window.history.state;
        if (next && next.kind === 'chat' && next.chatId) {
            var id = String(next.chatId);
            var changed = activeChatId !== id;
            activeChatId = id;
            setLayout(id);
            if (changed) deps.openChat(id, { fromHistory: true });
            return;
        }
        var hadChat = activeChatId != null;
        activeChatId = null;
        setLayout(null);
        if (hadChat) deps.closeChat({ fromHistory: true });
    }

    function applyViewport() {
        var viewport = deps.window.visualViewport;
        if (!viewport || Math.abs((viewport.scale || 1) - 1) > 0.01) return;
        deps.document.documentElement.style.setProperty('--bf-visual-height', viewport.height + 'px');
        deps.document.documentElement.style.setProperty('--bf-visual-top', viewport.offsetTop + 'px');
    }

    function init(options) {
        deps = options;
        app = deps.app || deps.document.querySelector('.app');
        backButton = deps.backButton || deps.document.getElementById('btnBackToList');
        chatHeader = deps.chatHeader || deps.document.getElementById('chatHeader');
        var url = new URL(deps.window.location.href);
        var directChatId = url.searchParams.get('chat');
        if (isMobile() && directChatId) {
            initialChatId = directChatId;
            url.searchParams.delete('chat');
        }
        var initialState = state('list');
        deps.window.history.replaceState(initialState, '', url.pathname + url.search + url.hash);

        if (backButton)
            backButton.addEventListener('click', function () {
                if (isMobile() && deps.window.history.state && deps.window.history.state.kind === 'chat')
                    deps.window.history.back();
                else if (isMobile()) showList();
            });
        deps.window.addEventListener('resize', function () {
            setLayout(activeChatId == null ? deps.getCurrentChatId() : activeChatId);
        });
        deps.window.addEventListener('popstate', onPopState);
        if (deps.window.visualViewport) {
            deps.window.visualViewport.addEventListener('resize', applyViewport);
            deps.window.visualViewport.addEventListener('scroll', applyViewport);
            applyViewport();
        }
        setLayout(null);
        window.__mobileShowChat = showChat;
        window.__mobileShowList = showList;
        // The initial URL entry becomes the list root. The resolved target is pushed by openChat once.
        if (directChatId) activeChatId = null;
    }

    function takeInitialChatId() {
        var id = initialChatId;
        initialChatId = null;
        return id;
    }

    window.BF.mobileNavigation = {
        init: init,
        openChat: openChat,
        closeToList: closeToList,
        syncUrl: syncUrl,
        back: closeToList,
        showChat: showChat,
        showPending: showPending,
        clearPending: clearPending,
        showList: showList,
        takeInitialChatId: takeInitialChatId
    };
})();
