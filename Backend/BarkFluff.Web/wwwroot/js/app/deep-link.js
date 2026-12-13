/**
 * Opens chats from the public profile cookie, URL and push notifications.
 * Requires: BF.api; optional BF.stickerPack
 * Exposes: BF.deepLink
 */
(function () {
    'use strict';

    window.BF = window.BF || {};

    var deps;
    var pendingChatId = null;
    var pendingFocusMessageId = null;
    var requestVersion = 0;
    var inFlight = null;

    function getCookie(name) {
        var m = document.cookie.match('(?:^|; )' + name.replace(/([.$?*|{}()[\]\\/+^])/g, '\\$1') + '=([^;]*)');
        return m ? decodeURIComponent(m[1]) : null;
    }

    function deleteOpenChatCookie() {
        var base = 'bf_open_chat=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT';
        document.cookie = base;
        if (/(^|\.)barkfluff\.com$/i.test(location.hostname)) {
            document.cookie = base + '; domain=.barkfluff.com';
        }
    }

    function findChat(chatId) {
        return (deps.getChats() || []).find(function (chat) {
            return String(chat.id) === String(chatId);
        });
    }

    function finishOpen(chatId, focusMessageId, chat) {
        if (chat && deps.addChat) deps.addChat(chat);
        pendingChatId = null;
        pendingFocusMessageId = null;
        inFlight = null;
        if (deps.setLoading) deps.setLoading(false);
        deps.openChat(chatId, focusMessageId, { fromDeepLink: true });
    }

    function createAbortController() {
        if (typeof AbortController !== 'undefined') return new AbortController();
        return { signal: null, abort: function () {} };
    }

    function openFromPush(chatId, focusMessageId) {
        if (chatId == null || String(chatId).trim() === '') return;
        var id = String(chatId);
        if (inFlight && pendingChatId === id) return;

        if (inFlight) inFlight.controller.abort();
        pendingChatId = id;
        pendingFocusMessageId = focusMessageId || null;
        var version = ++requestVersion;
        var known = findChat(id);
        if (known) {
            finishOpen(id, pendingFocusMessageId);
            return;
        }

        var controller = createAbortController();
        var request = { id: id, version: version, controller: controller };
        inFlight = request;
        if (deps.setLoading) deps.setLoading(true);
        Promise.resolve()
            .then(function () {
                if (request.version !== requestVersion || pendingChatId !== id) return null;
                return deps.getChat(id, controller.signal);
            })
            .then(function (chat) {
                if (request.version !== requestVersion || pendingChatId !== id) return;
                if (!chat) throw new Error('chat_unavailable');
                finishOpen(id, pendingFocusMessageId, chat);
            })
            .catch(function (error) {
                if (request.version !== requestVersion || pendingChatId !== id) return;
                inFlight = null;
                if (controller.signal && controller.signal.aborted) return;
                if (deps.setLoading) deps.setLoading(false);
                if (deps.onLoadError) deps.onLoadError(error, openPending);
            });
    }

    function openPending() {
        if (pendingChatId) openFromPush(pendingChatId, pendingFocusMessageId);
    }

    function cancelPending() {
        requestVersion++;
        if (inFlight) inFlight.controller.abort();
        inFlight = null;
        pendingChatId = null;
        pendingFocusMessageId = null;
        if (deps.setLoading) deps.setLoading(false);
    }

    // A public profile link resolves username -> person chat id, then the normal GetChat path loads metadata.
    function openFromCookie() {
        var uname = getCookie('bf_open_chat');
        if (!uname) return;
        deleteOpenChatCookie();
        uname = uname.trim();
        if (!uname) return;
        var version = ++requestVersion;

        return BF.api
            .searchUsers(uname, 0, 20)
            .then(function (data) {
                if (version !== requestVersion) return;
                var list = (data && data.users) || [];
                var target = list.find(function (user) {
                    return (user.username || '').toLowerCase() === uname.toLowerCase();
                });
                if (!target) return;
                return BF.api.getPersonChatId(target.id).then(function (result) {
                    if (version === requestVersion && result && result.chatId) {
                        if (deps.openAuthorizedChat) deps.openAuthorizedChat(result.chatId);
                        else openFromPush(result.chatId);
                    }
                });
            })
            .catch(function (error) {
                if (version !== requestVersion) return;
                if (deps.onLoadError) deps.onLoadError(error, null);
                else console.error('maybeOpenChatFromCookie failed:', error);
            });
    }

    function openFromUrl() {
        var url = new URL(window.location.href);
        var chatId = url.searchParams.get('chat');
        var stickerPackName = url.searchParams.get('stickers');
        if (!chatId && !stickerPackName) return;
        url.searchParams.delete('chat');
        url.searchParams.delete('call');
        url.searchParams.delete('stickers');
        window.history.replaceState({}, '', url.pathname + url.search + url.hash);
        if (chatId) openFromPush(chatId);
        if (stickerPackName && BF.stickerPack) BF.stickerPack.openByName(stickerPackName);
    }

    function init(options) {
        deps = options;
    }

    window.BF.deepLink = {
        init: init,
        openFromCookie: openFromCookie,
        openFromUrl: openFromUrl,
        openFromPush: openFromPush,
        openPending: openPending,
        cancelPending: cancelPending
    };
})();
