/**
 * Messenger page bootstrap — chat list, message area, search, profile, file upload.
 * Orchestrates BF.api, BF.realtime, BF.messages, BF.files, BF.utils, BF.tokens.
 * Loaded on /messenger page.
 */
(function () {
    'use strict';

    // --- Auth gate ---
    if (!BF.tokens.get()) { window.location.href = '/'; return; }

    var u = BF.utils;

    // --- My user ID from JWT ---
    var myUserId = null;
    var payload = u.parseJwtPayload(BF.tokens.getAccessToken());
    if (payload) myUserId = Number(payload['x-user-id']);

    // --- User cache ---
    var userCache = new Map();
    var userRequests = new Map();

    function getUser(userId) {
        if (userCache.has(userId)) return Promise.resolve(userCache.get(userId));
        if (userRequests.has(userId)) return userRequests.get(userId);
        var request = BF.api.getUser(userId).then(function (d) {
            if (d && d.user) { userCache.set(userId, d.user); return d.user; }
            return null;
        });
        userRequests.set(userId, request);
        request.then(function () { userRequests.delete(userId); }, function () { userRequests.delete(userId); });
        return request;
    }

    // --- State ---
    var chats = [];
    var resolvedChatMetadata = new Map();
    var chatOpenIntentVersion = 0;
    var currentChatId = null;
    var currentChatInfo = null;
    var currentChatType = 0; // ChatType: 0=REGULAR, 1=PRIVATE
    var currentChatPeerIsBot = false;
    var currentChatPeerIsRestricted = false;
    var messages = [];

    function getChatMetadata(chatId) {
        var id = String(chatId);
        var loaded = chats.find(function (chat) { return String(chat.id) === id; });
        return mergeChatMetadata(id, loaded);
    }

    function mergeChatMetadata(id, loaded) {
        var resolved = resolvedChatMetadata.get(id);
        if (loaded && resolved) return Object.assign({}, resolved, loaded);
        return loaded || resolved || null;
    }

    function setServerChats(value, appended) {
        chats = value;
        var updated = appended || chats;
        if (BF.history) {
            updated.forEach(BF.history.register);
            if (!appended || appended.some(function (chat) { return !resolvedChatMetadata.has(String(chat.id)); })) {
                BF.history.refreshCatalog();
            }
        }
        updated.forEach(function (chat) {
            var resolved = resolvedChatMetadata.get(String(chat.id));
            if (resolved) Object.assign(resolved, chat);
        });
    }

    function getKnownChats() {
        var known = chats.slice();
        var loadedIds = new Set(chats.map(function (chat) { return String(chat.id); }));
        resolvedChatMetadata.forEach(function (chat, id) {
            if (!loadedIds.has(id)) known.push(chat);
        });
        return known;
    }

    function moveLoadedChatToFront(chatId) {
        var chatIndex = chats.findIndex(function (chat) { return String(chat.id) === String(chatId); });
        if (chatIndex > 0) chats.unshift(chats.splice(chatIndex, 1)[0]);
        else if (chatIndex < 0) loadChats(true);
    }

    function updateChatMetadata(chat) {
        if (!chat || chat.id == null) return null;
        var id = String(chat.id);
        var existing = getChatMetadata(id) || {};
        var updated = Object.assign({}, existing, chat);
        var loadedIndex = chats.findIndex(function (item) { return String(item.id) === id; });
        if (loadedIndex >= 0) Object.assign(chats[loadedIndex], updated);
        resolvedChatMetadata.set(id, updated);
        if (BF.history) BF.history.register(updated);
        return updated;
    }

    function forgetChatMetadata(chatId) {
        resolvedChatMetadata.delete(String(chatId));
    }

    function removeChatMetadata(chatId) {
        var removed = getChatMetadata(chatId);
        if (BF.history && removed) BF.history.remove(chatId, Number(removed.chatType || 0));
        forgetChatMetadata(chatId);
        if (BF.chatList && BF.chatList.removeChat) BF.chatList.removeChat(chatId);
    }

    function beginChatOpenIntent() {
        chatOpenIntentVersion++;
        if (BF.deepLink) BF.deepLink.cancelPending();
        return chatOpenIntentVersion;
    }

    function openPersonChat(chatId, focusMessageId, options) {
        var openOptions = Object.assign({}, options || {}, { allowEmptyRegular: true });
        openChat(chatId, focusMessageId, openOptions);
    }
    // --- DOM refs ---
    var $ = function (sel) { return document.querySelector(sel); };
    var chatHeader = $('#chatHeader');
    var chatHeaderAvatar = $('#chatHeaderAvatar');
    var chatHeaderName = $('#chatHeaderName');
    var chatHeaderStatus = $('#chatHeaderStatus');
    var chatEmpty = $('#chatEmpty');
    var messagesArea = $('#messagesArea');
    var messagesInner = $('#messagesInner');
    var loadingMessages = $('#loadingMessages');
    var feedSkeleton = u.createFeedSkeleton(messagesInner);
    var inputBar = $('#inputBar');
    var soonToastEl = $('#soonToast');
    var chatReadOnlyBanner = $('#chatReadOnlyBanner');
    var messageInput = $('#messageInput');
    var sendButton = $('#sendBtn');
    var attachButton = $('#attachBtn');
    var stickerButton = $('#stickerBtn');
    var fileInput = $('#fileInput');
    var deepLinkStatus = null;
    var deepLinkRetry = null;

    // Settings and confirm overlays are managed by BF.settings module

    var groupMediaContent = $('#groupMediaContent');

    BF.mediaViewer.init({
        getCurrentChatId: function () { return currentChatId; }
    });
    var showMediaOverlay = BF.mediaViewer.show;

    function botBadgeMarkup() {
        var label = u.escapeHtml(BF.i18n.t('common.bot'));
        return '<span class="bot-badge" role="img" aria-label="' + label + '" title="' + label + '">' +
            BF.icons.html('bots') + '</span>';
    }

    // Кнопки звонков в шапке чата и в профиле.
    BF.chatCalls.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatInfo: function () { return currentChatInfo; },
        getPeerIsBot: function () { return currentChatPeerIsBot; },
        getPeerIsRestricted: function () { return currentChatPeerIsRestricted; },
        showToast: showToast,
        getMyUserId: function () { return myUserId; }
    });
    var setChatCallButtonsVisible = BF.chatCalls.setChatButtonsVisible;
    var setProfileCallButtonsVisible = BF.chatCalls.setProfileButtonsVisible;

    function setChatReadOnly(user) {
        currentChatPeerIsRestricted = u.isRestrictedUser(user);
        var label = currentChatPeerIsRestricted ? u.restrictedUserName(user) : '';
        chatReadOnlyBanner.hidden = !currentChatPeerIsRestricted;
        chatReadOnlyBanner.textContent = currentChatPeerIsRestricted
            ? BF.i18n.t(Number(user.accountStatus) === 1 ? 'accountRestriction.readOnlyBlocked' : 'accountRestriction.readOnlyDeleted')
            : '';
        [messageInput, sendButton, attachButton, stickerButton, fileInput].forEach(function (control) {
            if (control) control.disabled = currentChatPeerIsRestricted;
        });
        [$('#btnCallAudio'), $('#btnCallVideo')].forEach(function (button) {
            if (button) button.disabled = currentChatPeerIsRestricted;
        });
        setChatCallButtonsVisible(currentChatType !== 1 && !currentChatPeerIsBot);
        if (currentChatPeerIsRestricted) {
            stopTypingSend(true);
            chatHeaderName.textContent = label;
            chatHeaderAvatar.replaceChildren();
            chatHeaderAvatar.textContent = label[0] || '?';
            chatHeaderStatus.hidden = true;
        }
    }

    function ensureDeepLinkStatus() {
        if (deepLinkStatus) return;
        var card = chatEmpty.querySelector('.chat-empty-card');
        deepLinkStatus = document.createElement('div');
        deepLinkStatus.className = 'chat-empty-text';
        deepLinkStatus.hidden = true;
        deepLinkRetry = document.createElement('button');
        deepLinkRetry.type = 'button';
        deepLinkRetry.className = 'btn-secondary';
        deepLinkRetry.textContent = BF.i18n.t('search.retry');
        deepLinkRetry.hidden = true;
        card.appendChild(deepLinkStatus);
        card.appendChild(deepLinkRetry);
    }

    function setDeepLinkLoading(loading) {
        ensureDeepLinkStatus();
        deepLinkStatus.hidden = !loading;
        deepLinkRetry.hidden = true;
        deepLinkRetry.onclick = null;
        if (loading) {
            deepLinkStatus.textContent = BF.i18n.t('common.loading');
            if (currentChatId == null && BF.mobileNavigation) BF.mobileNavigation.showPending();
            else if (currentChatId != null) showToast(BF.i18n.t('common.loading'));
        } else if (BF.mobileNavigation) {
            BF.mobileNavigation.clearPending();
        }
    }

    function showDeepLinkError(error, retry) {
        ensureDeepLinkStatus();
        var updateNeeded = error && (error.code === 12 || /UNIMPLEMENTED/i.test(error.message || ''));
        deepLinkStatus.textContent = BF.i18n.t(updateNeeded ? 'chat.openUpdateNeeded' : 'common.loadError');
        deepLinkStatus.hidden = false;
        deepLinkRetry.textContent = BF.i18n.t('search.retry');
        deepLinkRetry.hidden = typeof retry !== 'function' || updateNeeded;
        deepLinkRetry.onclick = typeof retry === 'function' && !updateNeeded ? retry : null;
        if (currentChatId != null) showToast(deepLinkStatus.textContent, true);
        else if (BF.mobileNavigation) BF.mobileNavigation.showPending();
    }

    // ========== TAB TITLE, FAVICON, NOTIFICATIONS ==========

    BF.attention.init({
        getChats: getKnownChats,
        getCurrentChatId: function () { return currentChatId; }
    });
    var chatTabTitle = BF.attention.chatTabTitle;
    var updateTitleBadge = BF.attention.updateTitleBadge;
    var resetChatTabContext = BF.attention.resetChatTabContext;
    var setChatTabContext = BF.attention.setChatTabContext;
    var showNewMessageNotification = BF.attention.showNewMessageNotification;

    // ========== CHAT LIST ==========

    BF.chatList.init({
        getChats: function () { return chats; },
        setChats: setServerChats,
        getCurrentChatId: function () { return currentChatId; },
        getMyUserId: function () { return myUserId; },
        onChatRemoved: function (id) {
            var chat = getChatMetadata(id);
            if (BF.history && chat) BF.history.remove(id, Number(chat.chatType || 0));
            forgetChatMetadata(id);
        },
        getCachedUser: function (userId) { return userCache.get(userId); },
        getUser: getUser,
        isUserOnline: BF.presence.isOnline,
        collectOnlineUserIds: BF.presence.collectUserIds,
        updateTitleBadge: updateTitleBadge,
        openChat: openChat,
        closeCurrentChat: closeCurrentChat,
        botBadgeMarkup: botBadgeMarkup,
        showToast: showToast
    });
    var loadChats = BF.chatList.load;
    var renderChatList = BF.chatList.render;
    var refreshChatListQuiet = BF.chatList.refreshQuiet;

    // ========== PRESENCE (online statuses, typing indicator) ==========

    BF.presence.init({
        getChats: getKnownChats,
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatInfo: function () { return currentChatInfo; },
        getPeerIsBot: function () { return currentChatPeerIsBot; },
        getMyUserId: function () { return myUserId; },
        getCachedUser: function (userId) { return userCache.get(userId); },
        getUser: getUser
    });

    // ========== OPEN CHAT ==========

    function updateOpenChatUrl(chatId) {
        if (BF.mobileNavigation && BF.mobileNavigation.syncUrl) {
            BF.mobileNavigation.syncUrl(chatId);
            return;
        }
        var url = new URL(window.location.href);
        if (chatId == null) url.searchParams.delete('chat');
        else url.searchParams.set('chat', chatId);
        url.searchParams.delete('call');
        window.history.replaceState({}, '', url.pathname + url.search + url.hash);
    }

    function closeCurrentChat(options) {
        options = options || {};
        beginChatOpenIntent();
        if (currentChatId == null) return;

        if (currentChatType === 0 && BF.drafts) BF.drafts.flush(currentChatId);
        stopTypingSend(true);
        BF.presence.resetTyping();
        BF.realtime.unsubscribeTyping();
        if (BF.pinned && BF.pinned.closeForChat) BF.pinned.closeForChat();
        if (BF.personalization) BF.personalization.applyForChat(null);

        currentChatId = null;
        currentChatInfo = null;
        currentChatType = 0;
        currentChatPeerIsBot = false;
        currentChatPeerIsRestricted = false;
        messages = [];
        if (options.fromHistory) updateOpenChatUrl(null);
        BF.feed.reset();
        clearPendingReply(false);
        clearPendingEdit();
        closeContextMenu();

        feedSkeleton.clear();
        messagesInner.innerHTML = '';
        loadingMessages.classList.remove('visible');
        chatHeader.classList.remove('visible');
        messagesArea.classList.remove('visible');
        messagesArea.parentElement.classList.remove('visible');
        inputBar.classList.remove('visible', 'private-chat');
        chatEmpty.style.display = '';
        chatHeaderStatus.hidden = false;
        chatHeaderStatus.textContent = '';
        chatHeaderStatus.classList.remove('online');
        setChatCallButtonsVisible(false);
        BF.chatCalls.hideJoinBanner();
        setChatReadOnly(null);
        resetChatTabContext();
        if (BF.mobileNavigation) {
            if (!options.fromHistory) BF.mobileNavigation.closeToList();
            else BF.mobileNavigation.showList();
        } else if (window.__mobileShowList) window.__mobileShowList();
    }

    // «Избранное» в шапке: своё название и иконка вместо собственного аватара.
    function setSavedMessagesHeader(saved) {
        chatHeaderAvatar.classList.toggle('saved', saved);
        if (!saved) return;
        chatHeaderName.textContent = BF.i18n.t('savedMessages.title');
        chatHeaderAvatar.innerHTML = BF.icons.html('bookmark');
    }

    function openSavedMessages() {
        var intent = beginChatOpenIntent();
        BF.api
            .getPersonChatId(myUserId)
            .then(function (d) {
                if (intent !== chatOpenIntentVersion || !d || !d.chatId) return;
                openPersonChat(d.chatId, null, { intentId: intent });
                if (window.__mobileShowChat) window.__mobileShowChat();
            })
            .catch(function () {
                showToast(BF.i18n.t('common.loadError'), true);
            });
    }

    // focusMessageId — прыжок к сообщению после открытия (результат поиска сообщений).
    function openChat(chatId, focusMessageId, options) {
        options = options || {};
        if (options.intentId != null && options.intentId !== chatOpenIntentVersion) return;
        // «Звонки» и «Настройки» занимают место чата: выбор чата возвращает к нему.
        BF.pages.closeAll();
        if (options.fromDeepLink) chatOpenIntentVersion++;
        else if (!options.fromHistory && options.intentId == null) beginChatOpenIntent();
        if (chatId === currentChatId) {
            if (!options.fromHistory && BF.mobileNavigation) BF.mobileNavigation.openChat(chatId, options);
            if (focusMessageId) scrollToMessage(focusMessageId);
            return;
        }
        if (currentChatId && currentChatType === 0 && BF.drafts) BF.drafts.flush(currentChatId);
        stopTypingSend(true);
        BF.presence.resetTyping();
        BF.chatCalls.hideJoinBanner();

        var chatMeta = getChatMetadata(chatId);
        if (!chatMeta && options.allowEmptyRegular) {
            chatMeta = updateChatMetadata({
                id: String(chatId),
                chatType: 0,
                isGroupChat: false,
                title: '',
                picture: '',
                members: [],
                countUnread: 0,
                muted: false,
                lastMessage: null
            });
        }
        if (!chatMeta) {
            BF.deepLink.openFromPush(chatId, focusMessageId);
            return;
        }
        if (!options.fromHistory && BF.mobileNavigation) BF.mobileNavigation.openChat(chatId, options);
        setSavedMessagesHeader(false);
        if (chatMeta && chatMeta.chatType === 1) {
            openPrivateChat(chatMeta, focusMessageId);
            return;
        }

        if (BF.pinned && BF.pinned.openForChat) BF.pinned.openForChat(chatId);

        currentChatId = chatId;
        updateOpenChatUrl(chatId);
        if (BF.personalization) BF.personalization.applyForChat(chatId);
        BF.realtime.subscribeTyping(chatId);
        currentChatInfo = null;
        currentChatType = chatMeta ? chatMeta.chatType : 0;
        currentChatPeerIsBot = false;
        currentChatPeerIsRestricted = false;
        setChatReadOnly(null);
        messages = [];
        BF.feed.reset();
        clearPendingReply(false);
        clearPendingEdit();
        closeContextMenu();
        chatEmpty.style.display = 'none';
        chatHeader.classList.add('visible');
        messagesArea.parentElement.classList.add('visible');
        messagesArea.classList.add('visible');
        messagesInner.innerHTML = '';
        inputBar.classList.add('visible');
        inputBar.classList.remove('private-chat');
        feedSkeleton.schedule(function () {
            return chatId === currentChatId;
        });
        chatHeaderStatus.hidden = false;
        chatHeaderStatus.textContent = '';
        chatHeaderStatus.classList.remove('online');
        // Шапка сразу показывает чат из списка; getChatInfo уточнит название и аватар.
        chatHeaderName.textContent = chatMeta ? chatMeta.title || BF.i18n.t('common.chat') : '';
        if (chatMeta && chatMeta.picture) chatHeaderAvatar.innerHTML = '<img src="' + u.escapeHtml(chatMeta.picture) + '" alt="">';
        else chatHeaderAvatar.textContent = chatMeta ? (chatMeta.title || '?')[0].toUpperCase() : '';
        if (BF.chatList.isSavedMessages(chatMeta, myUserId)) setSavedMessagesHeader(true);
        setChatCallButtonsVisible(true);

        // Reset unread count for the opened chat
        var openedChat = chats.find(function (c) { return c.id === chatId; });
        if (openedChat && openedChat.countUnread > 0) {
            openedChat.countUnread = 0;
            updateTitleBadge();
        }

        renderChatList();

        var historyMode = BF.history && BF.history.enabled(currentChatType);
        var openIntent = chatOpenIntentVersion;
        function showInitialMessages(data) {
            if (chatId !== currentChatId || openIntent !== chatOpenIntentVersion) return;
            feedSkeleton.clear();
            if (!data || !data.messages) return;
            if (BF.feed.adoptWindow) BF.feed.adoptWindow(data);
            messages = data.messages;
            BF.sendQueue.mergePendingUploadsIntoMessages(chatId);
            var unreadId = currentChatInfo && currentChatInfo.firstUnreadMessageId;
            return renderMessages().then(function () {
                if (focusMessageId) scrollToMessage(focusMessageId);
                else settleScroll(unreadId);
                if (BF.feed.restoreHistoryReads) BF.feed.restoreHistoryReads();
                BF.markRead.schedule();
                restoreChatDraft(chatId);
            });
        }
        if (historyMode) {
            currentChatInfo = chatMeta;
            BF.feed.loadPage(chatId, focusMessageId || chatMeta.firstUnreadMessageId || 0, 30, 10)
                .then(showInitialMessages).catch(function () { if (chatId === currentChatId) feedSkeleton.clear(); });
        }
        BF.api.getChatInfo(chatId).then(function (info) {
            if (chatId !== currentChatId) return null;
            if (!info || info.error) { feedSkeleton.clear(); return; }
            currentChatInfo = info;

            chatHeaderName.textContent = info.title || BF.i18n.t('common.chat');
            if (info.picture) chatHeaderAvatar.innerHTML = '<img src="' + u.escapeHtml(info.picture) + '" alt="">';
            else chatHeaderAvatar.textContent = (info.title || '?')[0].toUpperCase();
            if (BF.chatList.isSavedMessages(info, myUserId)) {
                setSavedMessagesHeader(true);
                chatHeaderStatus.hidden = true;
                setChatCallButtonsVisible(false);
                resetChatTabContext();
            } else if (!info.isGroupChat && info.membersId && info.membersId.length > 0) {
                var peerId = info.membersId.find(function (id) { return id !== myUserId; });
                if (peerId) {
                    getUser(peerId).then(function (peer) {
                        if (chatId !== currentChatId || !peer) return;
                        var fav = peer.profilePicturePreview || peer.profilePicture || info.picture || null;
                        setChatTabContext(chatTabTitle(peer), fav);

                        currentChatPeerIsBot = !!peer.isBot;
                        setChatCallButtonsVisible(!currentChatPeerIsBot);
                        setChatReadOnly(peer);
                        if (!currentChatPeerIsRestricted) chatHeaderName.appendChild(BF.userBadges.createSlot(peerId));
                        if (currentChatPeerIsBot) {
                            chatHeaderStatus.hidden = true;
                            return;
                        }
                        if (currentChatPeerIsRestricted) return;

                        BF.presence.subscribeFor([peerId]);
                        // Fetch current online status via unary RPC to show immediately
                        BF.api.getOnlineStatus([peerId]).then(function (data) {
                            if (data && data.statuses && data.statuses.length > 0) {
                                var s = data.statuses[0];
                                BF.presence.handleStatus(s.userId, s.status, s.lastSeen);
                            }
                        }).catch(function () {});
                    }).catch(function () {
                        loadingMessages.classList.remove('visible');
                        showToast(BF.i18n.t('common.loadError'), true);
                    });
                }
            } else {
                chatHeaderStatus.textContent = BF.i18n.tp('group.memberCount', info.membersId ? info.membersId.length : 0);
                chatHeaderStatus.classList.remove('online');
                chatHeaderStatus.hidden = false;
                setChatCallButtonsVisible(true);
                BF.chatCalls.refreshJoinBanner();
                // Для группового чата — сбрасываем кастомный контекст вкладки
                resetChatTabContext();
            }

            if (historyMode) return null;
            var fromId = info.firstUnreadMessageId || 0;
            return BF.api.listMessages(chatId, fromId, 30, 10);
        }).then(function (data) {
            if (!historyMode) return showInitialMessages(data);
        }).catch(function () {
            if (chatId === currentChatId) feedSkeleton.clear();
        });
    }

    // ========== MESSAGE FEED ==========

    BF.feed.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatType: function () { return currentChatType; },
        getCurrentChatInfo: function () { return currentChatInfo; },
        getMyUserId: function () { return myUserId; },
        getMessages: function () { return messages; },
        setMessages: function (value) { messages = value; },
        getUser: getUser,
        showMediaOverlay: showMediaOverlay,
        mergePendingUploads: BF.sendQueue.mergePendingUploadsIntoMessages,
        onPendingCancel: BF.sendQueue.cancelPendingSend,
        onPendingRetry: BF.sendQueue.retryPendingSend,
        decryptPrivateBatch: BF.privateChatUI.decryptMessages,
        getCachedUser: function (id) { return userCache.get(id); },
        showToast: showToast
    });
    var renderMessages = BF.feed.render;
    var appendMessageToView = BF.feed.append;
    var scrollToBottom = BF.feed.scrollToBottom;
    var settleScroll = BF.feed.settleScroll;
    var scrollToMessage = BF.feed.scrollToMessage;
    var buildMessageViewElement = BF.feed.buildElement;

    // ========== SEND QUEUE (pending sends, uploads, attach) ==========

    BF.sendQueue.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatType: function () { return currentChatType; },
        getMyUserId: function () { return myUserId; },
        getChats: function () { return chats; },
        getChatMetadata: getChatMetadata,
        updateChatMetadata: updateChatMetadata,
        getMessages: function () { return messages; },
        canSend: function () { return !currentChatPeerIsRestricted; },
        renderChatList: renderChatList,
        showToast: showToast
    });

    // ========== COMPOSER ==========

    BF.composer.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatType: function () { return currentChatType; },
        getMessages: function () { return messages; },
        getMyUserId: function () { return myUserId; },
        getUser: getUser,
        renderChatList: renderChatList,
        onSubmit: BF.sendQueue.sendMessage,
        onSendFiles: BF.sendQueue.sendMessageWithFiles
    });
    var stopTypingSend = BF.composer.stopTyping;
    var setPendingReply = BF.composer.setReply;
    var clearPendingReply = BF.composer.clearReply;
    var setPendingEdit = BF.composer.setEdit;
    var clearPendingEdit = BF.composer.clearEdit;
    var restoreChatDraft = BF.composer.restoreDraft;

    // ========== MARK AS READ ==========

    BF.markRead.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatType: function () { return currentChatType; },
        getMessages: function () { return messages; },
        getMyUserId: function () { return myUserId; },
        showToast: showToast
    });

    // ========== MESSAGE EVENTS (incoming, read, edited, deleted, pinned) ==========

    BF.messageEvents.init({
        getChats: getKnownChats,
        getChatMetadata: getChatMetadata,
        updateChatMetadata: updateChatMetadata,
        reorderChat: moveLoadedChatToFront,
        getCurrentChatId: function () { return currentChatId; },
        getMyUserId: function () { return myUserId; },
        getMessages: function () { return messages; },
        reconcilePendingUpload: BF.sendQueue.reconcilePendingUpload,
        renderChatList: renderChatList,
        loadChats: loadChats,
        showNewMessageNotification: showNewMessageNotification,
        updateTitleBadge: updateTitleBadge,
        isChatMuted: BF.attention.isChatMuted,
        appendMessageToView: appendMessageToView,
        scrollToBottom: scrollToBottom,
        renderMessages: renderMessages,
        buildMessageViewElement: buildMessageViewElement,
        showToast: showToast
    });
    var applyMessageEdit = BF.messageEvents.applyEdit;
    var applyMessageDelete = BF.messageEvents.applyDelete;

    // ========== CONNECTION STATUS, RESYNC, RETURN TO THE TAB ==========

    BF.connection.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatType: function () { return currentChatType; },
        getMyUserId: function () { return myUserId; },
        getMessages: function () { return messages; },
        setMessages: function (value) { messages = value; },
        setCurrentChatInfo: function (value) { currentChatInfo = value; },
        refreshChatList: refreshChatListQuiet,
        reloadPrivateChat: function () { return reloadCurrentPrivateChat(); },
        mergePendingUploads: BF.sendQueue.mergePendingUploadsIntoMessages,
        reconcilePendingUpload: BF.sendQueue.reconcilePendingUpload,
        renderMessages: renderMessages,
        appendMessageToView: appendMessageToView,
        scrollToBottom: scrollToBottom,
        applyMessageDelete: applyMessageDelete,
        applyMessageEdit: applyMessageEdit
    });

    // ========== SEARCH ==========

    BF.search.init({
        getChats: getKnownChats,
        updateChatMetadata: updateChatMetadata,
        getCachedUser: function (userId) { return userCache.get(userId); },
        getMyUserId: function () { return myUserId; },
        beginOpenIntent: beginChatOpenIntent,
        showToast: showToast,
        openChat: openChat,
        openPersonChat: openPersonChat
    });

    // ========== PROFILE OVERLAY ==========

    BF.chatMedia.init({
        getCurrentChatId: function () { return currentChatId; },
        showMediaOverlay: showMediaOverlay
    });
    BF.chatBackground.init();
    BF.profile.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatInfo: function () { return currentChatInfo; },
        isUserOnline: BF.presence.isOnline,
        getOnlineEntry: BF.presence.getEntry,
        botBadgeMarkup: botBadgeMarkup,
        setCallButtonsVisible: setProfileCallButtonsVisible,
        showToast: showToast
    });

    var groupMediaPanels = BF.chatMedia.createPanels(groupMediaContent);

    BF.groupInfo.init({
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatInfo: function () { return currentChatInfo; },
        getMyUserId: function () { return myUserId; },
        getChats: function () { return chats; },
        getUser: getUser,
        renderChatList: renderChatList,
        showToast: groupToast,
        escapeHtml: u.escapeHtml,
        chatHeaderName: chatHeaderName,
        chatHeaderAvatar: chatHeaderAvatar,
        groupMediaPanels: groupMediaPanels,
        setMediaTabActive: BF.chatMedia.setTabActive,
        renderChatMedia: BF.chatMedia.render,
        openChatBackgroundSelector: BF.chatBackground.open
    });
    var openGroupInfo = BF.groupInfo.open;

    function onChatHeaderClick() {
        if (!currentChatInfo) return;
        if (currentChatInfo.isGroupChat) { openGroupInfo(); return; }
        var peerId = (currentChatInfo.membersId || []).find(function (id) { return id !== myUserId; });
        if (peerId) BF.profile.open(peerId);
    }
    chatHeaderAvatar.addEventListener('click', onChatHeaderClick);
    chatHeaderName.addEventListener('click', onChatHeaderClick);

    // ========== GROUP INFO PANEL ==========

    // Пункт навигации отражает открытый раздел: «Звонки» и «Настройки» открываются
    // оверлеями и закрываются разными путями (кнопка, фон, Escape), поэтому следим за классом.
    function syncNavWithOverlays() {
        var callsOverlay = $('#callHistoryOverlay');
        var settingsOverlay = $('#settingsOverlay');
        var items = { navChats: $('#navChats'), navCalls: $('#navCalls'), navSettings: $('#navSettings') };
        function sync() {
            var current = settingsOverlay.classList.contains('visible') ? 'navSettings'
                : callsOverlay.classList.contains('visible') ? 'navCalls'
                : 'navChats';
            Object.keys(items).forEach(function (id) {
                var active = id === current;
                items[id].classList.toggle('active', active);
                if (active) items[id].setAttribute('aria-current', 'page');
                else items[id].removeAttribute('aria-current');
            });
        }
        var observer = new MutationObserver(sync);
        observer.observe(callsOverlay, { attributes: true, attributeFilter: ['class'] });
        observer.observe(settingsOverlay, { attributes: true, attributeFilter: ['class'] });
        sync();
    }

    function showToast(text, isError) {
        if (!soonToastEl) return;
        if (showToast._t) clearTimeout(showToast._t);
        soonToastEl.textContent = text;
        soonToastEl.classList.toggle('error', !!isError);
        soonToastEl.classList.add('visible');
        showToast._t = setTimeout(function () {
            soonToastEl.classList.remove('visible');
            soonToastEl.classList.remove('error');
            soonToastEl.textContent = BF.i18n.t('common.comingSoon');
        }, 1800);
    }

    function groupToast(text) {
        showToast(text, false);
    }

    // ========== SETTINGS MODAL ==========

    BF.settings.init({ myUserId: myUserId });
    BF.attach.init();
    BF.sidebarResize.init();
    if (BF.pendingSends) {
        BF.pendingSends.init(myUserId);
        if (BF.pendingFiles) BF.pendingFiles.init(myUserId);
        BF.sendQueue.restorePendingSends();
    }
    if (BF.drafts) BF.drafts.init(myUserId);
    if (BF.imageEditor) BF.imageEditor.init();
    $('#navChats').addEventListener('click', function () {
        if (!BF.pages.isOpen()) return;
        BF.pages.closeAll();
        // На мобильном список чатов — основной экран: раздел закрывается к нему, а не к чату под ним.
        if (window.__mobileShowList) window.__mobileShowList();
    });
    $('#savedMessagesBtn').addEventListener('click', openSavedMessages);
    $('#navSettings').addEventListener('click', function () { BF.settings.open(); });
    BF.callHistory.init({
        getChats: getKnownChats,
        getUser: getUser,
        beginOpenIntent: beginChatOpenIntent,
        isOpenIntentCurrent: function (intentId) { return intentId === chatOpenIntentVersion; },
        openChat: openChat,
        openPersonChat: openPersonChat,
        showToast: showToast
    });
    $('#navCalls').addEventListener('click', function () { BF.callHistory.open(); });
    syncNavWithOverlays();

    // ========== STICKER PICKER ==========

    // Отправленный стикер: в ленту (если чат всё ещё открыт) и наверх списка чатов.
    function onStickerSent(sentChatId, msg) {
        if (sentChatId === currentChatId && !messages.some(function (m) { return m.id === msg.id; })) {
            messages.push(msg);
            appendMessageToView(msg, null, { animate: true }).then(scrollToBottom);
        }
        var chatIdx = chats.findIndex(function (c) { return c.id === sentChatId; });
        if (chatIdx >= 0) {
            var chat = chats[chatIdx];
            chat.lastMessage = msg;
            chats.splice(chatIdx, 1);
            chats.unshift(chat);
            renderChatList();
        }
    }

    BF.stickerPicker.init({
        getMyUserId: function () { return myUserId; },
        getCurrentChatId: function () { return currentChatId; },
        getCurrentChatType: function () { return currentChatType; },
        onSent: onStickerSent,
        showToast: showToast
    });

    // ========== FORWARD DIALOG ==========

    BF.forward.init({
        getChats: getKnownChats,
        showToast: showToast
    });

    // ========== MESSAGE CONTEXT MENU ==========

    BF.messageMenu.init({
        getCurrentChatType: function () { return currentChatType; },
        getMessages: function () { return messages; },
        setReply: setPendingReply,
        setEdit: setPendingEdit,
        forward: BF.forward.open,
        requestDelete: BF.messageEvents.requestDelete,
        showToast: showToast
    });
    var closeContextMenu = BF.messageMenu.close;

    // ========== PROACTIVE TOKEN REFRESH ==========

    setInterval(function () {
        if (BF.tokens.isAccessExpired()) {
            BF.clients.refreshToken().then(function (token) {
                if (token) BF.realtime.reconnect();
            });
        }
    }, 60000);

    // ========== DEEP-LINK (cookie, ?chat=, push) ==========

    BF.deepLink.init({
        getChats: getKnownChats,
        getChat: BF.api.getChat,
        addChat: updateChatMetadata,
        openChat: openChat,
        openAuthorizedChat: openPersonChat,
        setLoading: setDeepLinkLoading,
        onLoadError: showDeepLinkError
    });

    BF.mobileNavigation.init({
        app: $('.app'),
        backButton: $('#btnBackToList'),
        chatHeader: chatHeader,
        getCurrentChatId: function () { return currentChatId; },
        openChat: function (chatId, options) { openChat(chatId, null, options); },
        closeChat: closeCurrentChat,
        cancelPendingOpen: beginChatOpenIntent,
        window: window,
        document: document
    });

    // ========== INIT ==========

    if (BF.push && BF.push.init) BF.push.init(payload && payload['x-user-id']);

    BF.privateChatUI.init({
        getCurrentChatId: function () { return currentChatId; },
        setCurrentChatId: function (chatId) { currentChatId = chatId; },
        getCurrentChatType: function () { return currentChatType; },
        setCurrentChatType: function (chatType) { currentChatType = chatType; },
        setCurrentChatInfo: function (chatInfo) { currentChatInfo = chatInfo; },
        setCurrentChatPeerIsBot: function (isBot) { currentChatPeerIsBot = isBot; },
        setChatReadOnly: setChatReadOnly,
        getMyUserId: function () { return myUserId; },
        getChats: function () { return chats; },
        getChatMetadata: getChatMetadata,
        updateChatMetadata: updateChatMetadata,
        removeChatMetadata: removeChatMetadata,
        closeCurrentChat: closeCurrentChat,
        getMessages: function () { return messages; },
        setMessages: function (value) { messages = value; BF.feed.clearNewerGap(true); },
        setNoMoreOlder: BF.feed.setNoMoreOlder,
        stopTypingSend: stopTypingSend,
        updateOpenChatUrl: updateOpenChatUrl,
        clearPendingReply: clearPendingReply,
        clearPendingEdit: clearPendingEdit,
        closeContextMenu: closeContextMenu,
        setChatCallButtonsVisible: setChatCallButtonsVisible,
        resetChatTabContext: resetChatTabContext,
        setChatTabContext: setChatTabContext,
        chatTabTitle: chatTabTitle,
        getUser: getUser,
        escapeHtml: u.escapeHtml,
        renderChatList: renderChatList,
        updateTitleBadge: updateTitleBadge,
        renderMessages: renderMessages,
        scrollToBottom: scrollToBottom,
        appendMessageToView: appendMessageToView,
        loadChats: loadChats,
        showNewMessageNotification: showNewMessageNotification,
        announceIncoming: BF.feed.announceIncoming
    });
    var openPrivateChat = BF.privateChatUI.open;
    var reloadCurrentPrivateChat = BF.privateChatUI.reload;

    window.addEventListener('bf-pwa-update', function () {
        if (window.confirm(BF.i18n.t('pwa.updateAvailable'))) BF.push.applyUpdate();
    });

    if (BF.pinned && BF.pinned.init) {
        BF.pinned.init({
            getMyUserId: function () { return myUserId; },
            getCurrentChatInfo: function () { return currentChatInfo; },
            getUser: getUser,
            showMediaOverlay: showMediaOverlay,
            scrollToMessage: scrollToMessage
        });
    }

    if (BF.history) BF.history.start({
        endpoint: BF.node.origin(), account: payload && payload['x-user-id'],
        temporary: BF.tokens.isTemporary && BF.tokens.isTemporary(),
        getVisibleChat: function () { return currentChatId; },
        getVisibleMessages: function () { return messages; },
        onDegraded: function (error) {
            console.warn(error && error.message === 'history_browser_proto_outdated'
                ? '[history] Browser protocol bundle outdated; using legacy history until update.'
                : '[history] Persistent history unavailable; using session memory.');
        },
        onChange: function (chatId, type) {
            if (type === 1 && !BF.privateChat.hasKey(chatId)) return;
            if (String(currentChatId) === chatId && currentChatType === type) BF.feed.refreshHistory();
        },
        onCatalog: function (items, cached) {
            BF.i18n.ready.then(function () {
                var changed = false;
                var loadedById = new Map();
                chats.forEach(function (chat) {
                    var id = String(chat.id);
                    if (!loadedById.has(id)) loadedById.set(id, chat);
                });
                items.forEach(function (chat) {
                    var loaded = loadedById.get(String(chat.id));
                    var previous = mergeChatMetadata(String(chat.id), loaded);
                    if (cached && previous) return;
                    if (previous && previous.lastMessage && chat.lastMessage && previous.lastMessage.serverSequence > chat.lastMessage.serverSequence) {
                        chat = Object.assign({}, chat, { lastMessage: previous.lastMessage, countUnread: previous.countUnread });
                    }
                    if (String(currentChatId) === String(chat.id)) chat = Object.assign({}, chat, { countUnread: 0 });
                    resolvedChatMetadata.set(String(chat.id), chat);
                    if (!cached && loaded && JSON.stringify(loaded) !== JSON.stringify(chat)) {
                        Object.assign(loaded, chat);
                        changed = true;
                    }
                });
                if (cached && !chats.length) {
                    chats = items.slice(0, 50);
                    changed = true;
                }
                if (changed) {
                    renderChatList();
                    updateTitleBadge();
                }
            });
        },
        onUnavailable: function (chatId, type) {
            resolvedChatMetadata.delete(chatId);
            if (BF.chatList && BF.chatList.removeChat) BF.chatList.removeChat(chatId);
            if (String(currentChatId) === chatId && currentChatType === type) closeCurrentChat();
        }
    });

    // Первый рендер — только после загрузки словаря, иначе список успеет отрисоваться на ключах.
    BF.i18n.ready.then(function () {
        if (BF.folders && BF.folders.init) {
            BF.folders.setOnChange(function () { renderChatList(); });
            return BF.folders.init().then(function () {
                return loadChats(true);
            });
        }
        return loadChats(true);
    }).then(updateTitleBadge).then(BF.deepLink.openFromCookie).then(function () {
        BF.deepLink.openFromUrl();
        var initialChatId = BF.mobileNavigation.takeInitialChatId();
        if (initialChatId) BF.deepLink.openFromPush(initialChatId);
    }).then(BF.deepLink.openPending);

    // Смена языка в настройках — перерисовать динамические части интерфейса.
    BF.i18n.onChange(function () {
        renderChatList();
        updateTitleBadge();
        if (BF.folders && BF.folders.renderTabs) BF.folders.renderTabs();
        if (currentChatId) {
            if (currentChatType === 1) {
                var chat = getChatMetadata(currentChatId);
                if (chat) openPrivateChat(chat);
            } else {
                openChat(currentChatId);
            }
        }
    });

    if (navigator.serviceWorker) {
        navigator.serviceWorker.addEventListener('message', function (event) {
            var data = event.data || {};
            if (data.type === 'bf-push-open') BF.deepLink.openFromPush(data.chatId);
        });
    }

    if (BF.newchat && BF.newchat.init) {
        BF.newchat.init({
            openChat: openChat,
            openPersonChat: openPersonChat,
            beginOpenIntent: beginChatOpenIntent,
            getMyUserId: function () { return myUserId; },
            getChats: function () { return chats; },
            getCachedUser: function (userId) { return userCache.get(userId); },
            showToast: showToast,
            upsertChat: function (chat) {
                var idx = chats.findIndex(function (c) { return c.id === chat.id; });
                if (idx >= 0) chats[idx] = chat; else chats.unshift(chat);
                renderChatList();
                openChat(chat.id);
                if (window.__mobileShowChat) window.__mobileShowChat();
            }
        });
    }

    if (BF.cmdPalette && BF.cmdPalette.init) {
        BF.cmdPalette.init({
            getChats: function () { return chats; },
            openChat: function (chatId) {
                openChat(chatId);
                if (window.__mobileShowChat) window.__mobileShowChat();
            }
        });
    }

    if (BF.stickerPack && BF.stickerPack.init) {
        BF.stickerPack.init({ onStickerSend: BF.stickerPicker.send, showToast: showToast });
    }

    BF.realtime.startAll();
    if (BF.calls && BF.calls.start) BF.calls.start();

    // Метаданные ноды (в т.ч. отдельный файловый адрес): на самой ноде экрана выбора
    // не было, а адрес мог и поменяться. Промах не мешает — файлы пойдут по адресам Files.
    BF.node.refreshMeta();

    if (BF.personalization && BF.personalization.init) BF.personalization.init();

})();
