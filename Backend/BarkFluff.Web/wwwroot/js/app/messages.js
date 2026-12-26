/**
 * Message rendering — bubbles, attachments, image grid, audio, video, documents.
 * Requires: BF.utils, BF.files
 * Exposes: BF.messages
 */
(function () {
    'use strict';

    window.BF = window.BF || {};

    var u = function () { return BF.utils; };
    var singleMediaResizeBound = false;

    function singleMediaWidth(naturalWidth, ratio) {
        var viewportWidth = window.innerWidth || 464;
        var maxWidth = Math.min(400, Math.max(1, viewportWidth - 64));
        var width = Math.min(naturalWidth > 0 ? naturalWidth : maxWidth, maxWidth);
        if (ratio < 1) width = Math.min(width, maxWidth * 0.7);
        return width;
    }

    function updateSingleMediaGridSize(grid) {
        var ratio = Number(grid.dataset.mediaRatio) || 4 / 3;
        var naturalWidth = Number(grid.dataset.mediaNaturalWidth) || 0;
        var width = singleMediaWidth(naturalWidth, ratio);
        grid.style.width = width + 'px';
        var renderedWidth = grid.offsetWidth || (grid.getBoundingClientRect ? grid.getBoundingClientRect().width : 0);
        if (renderedWidth > 0) width = Math.min(width, renderedWidth);
        var height = Math.max(120, Math.min(width / ratio, width + 100));
        width = Math.min(width, height * ratio);
        grid.style.width = width + 'px';
        grid.style.height = height + 'px';
        grid.style.aspectRatio = width + ' / ' + height;
    }

    function bindSingleMediaResize() {
        if (singleMediaResizeBound || !window.addEventListener) return;
        singleMediaResizeBound = true;
        window.addEventListener('resize', function () {
            if (!document.querySelectorAll) return;
            Array.prototype.forEach.call(document.querySelectorAll('.attach-media-grid.layout-single'), function (grid) {
                updateSingleMediaGridSize(grid);
            });
        });
    }

    function normalizeProgress(percent) {
        return Math.max(0, Math.min(100, Number(percent) || 0));
    }

    function updateMessageStatus(statusEl, isRead, isPending) {
        var name = isPending ? 'sending' : (isRead ? 'read' : 'delivered');
        var iconClass = 'msg-status-icon'
            + (isRead ? ' msg-status-icon--read' : '')
            + (isPending ? ' msg-status-icon--pending' : '');
        statusEl.replaceChildren(BF.icons.element(name, iconClass));
        statusEl.setAttribute('aria-label', BF.i18n.t(isPending ? 'message.status.sending' : (isRead ? 'message.status.read' : 'message.status.delivered')));
    }

    // --- Audio Player Singleton ---
    function setPlayButtonState(btn, playing) {
        btn.innerHTML = BF.icons.html(playing ? 'pause' : 'play');
        btn.setAttribute('aria-label', BF.i18n.t(playing ? 'attachment.audio.pause' : 'attachment.audio.play'));
    }

    var AudioPlayer = {
        current: null,
        play: function (item) {
            if (this.current && this.current !== item) {
                this.current.audio.pause();
                setPlayButtonState(this.current.playBtn, false);
            }
            if (item.resolvingDuration) {
                item.resolvingDuration = false;
                item.audio.currentTime = 0;
            }
            item.audio.play();
            setPlayButtonState(item.playBtn, true);
            this.current = item;
        },
        pause: function () {
            if (!this.current) return;
            this.current.audio.pause();
            setPlayButtonState(this.current.playBtn, false);
        },
        toggle: function (item) {
            if (this.current === item && !item.audio.paused) this.pause();
            else this.play(item);
        }
    };

    // --- Attachment rendering ---

    function normType(a) {
        if (a.type === 7 || a.type === '7') return 'STICKER';
        if (a.type === 8 || a.type === '8') return 'FORWARDED_MESSAGE';
        return a.type;
    }

    function renderAttachments(attachments, bubble, onMediaClick) {
        if (!attachments || attachments.length === 0) return;

        var media = [], stickers = [], audios = [], docs = [];
        attachments.forEach(function (a) {
            var t = normType(a);
            if (t === 'FORWARDED_MESSAGE') return;
            var norm = (t !== a.type) ? Object.assign({}, a, { type: t }) : a;
            switch (t) {
                case 'IMAGE': case 'GIF': case 'VIDEO': media.push(norm); break;
                case 'STICKER': stickers.push(norm); break;
                case 'AUDIO': case 'VOICE': audios.push(norm); break;
                default: docs.push(norm); break;
            }
        });

        if (media.length === 0 && stickers.length === 0 && audios.length === 0 && docs.length === 0) return;

        var div = document.createElement('div');
        div.className = 'msg-attachments';

        if (media.length > 0) renderMediaGrid(media, div, onMediaClick);
        if (stickers.length > 0) renderStickers(stickers, div);
        if (audios.length > 0) renderAudios(audios, div);
        if (docs.length > 0) renderDocs(docs, div);

        bubble.appendChild(div);
    }

    function renderForwardedBlock(fwd, container, onMediaClick) {
        if (!fwd) return;
        var box = document.createElement('div');
        box.className = 'fwd-block';
        var author = document.createElement('div');
        author.className = 'fwd-author';
        author.textContent = fwd.authorName || '';
        box.appendChild(author);

        if (fwd.attachments && fwd.attachments.length > 0) {
            renderAttachments(fwd.attachments, box, onMediaClick);
        }

        if (fwd.text) {
            var txt = document.createElement('div');
            txt.className = 'fwd-text md';
            txt.innerHTML = u().renderMarkdown(fwd.text);
            box.appendChild(txt);
        }

        container.appendChild(box);
    }

    // Цитата ответа строится из ReplyInfo, который сервер резолвит из живого оригинала.
    // Раньше сюда приходил снапшот, и правка оригинала в цитате не отражалась.
    function renderReplyQuote(reply, container, onClick) {
        if (!reply) return;
        var q = document.createElement('div');
        q.className = 'reply-quote';

        var au = document.createElement('div');
        au.className = 'rq-author';
        var t = document.createElement('div');
        t.className = 'rq-text';

        if (reply.isDeleted) {
            // Сервер не отдаёт содержимое удалённого оригинала — цитата не должна быть
            // способом его прочитать, и переходить по ней некуда.
            q.classList.add('deleted');
            au.textContent = 'Сообщение удалено';
            t.textContent = '';
            q.appendChild(au);
            q.appendChild(t);
            container.appendChild(q);
            return;
        }

        if (reply.messageId) q.dataset.origId = reply.messageId;
        au.textContent = reply.senderName || '';
        if (reply.textPreview) t.textContent = reply.textPreview;
        else if (reply.firstAttachmentType) t.innerHTML = u().attachmentPreviewHtml(reply.firstAttachmentType);
        q.appendChild(au);
        q.appendChild(t);

        if (typeof onClick === 'function') {
            q.addEventListener('click', function (e) {
                e.stopPropagation();
                onClick(reply.messageId);
            });
        }

        container.appendChild(q);
    }


    function mediaAspectRatio(attachment) {
        var width = Number(attachment.imageWidth) || 0;
        var height = Number(attachment.imageHeight) || 0;
        if (width > 0 && height > 0) return width / height;
        return attachment.type === 'VIDEO' ? 16 / 9 : 4 / 3;
    }

    function balancedMediaRows(ratios, width) {
        var best = new Array(ratios.length + 1);
        best[0] = { score: 0, rows: [] };
        for (var end = 1; end <= ratios.length; end++) {
            for (var count = 1; count <= 3 && count <= end; count++) {
                var start = end - count;
                var previous = best[start];
                if (!previous) continue;
                var rowRatios = ratios.slice(start, end);
                var sum = rowRatios.reduce(function (total, ratio) { return total + ratio; }, 0);
                var naturalHeight = width / sum;
                var height = Math.max(120, Math.min(width + 100, naturalHeight));
                var tileRatio = (width / count) / height;
                var cropCost = rowRatios.reduce(function (cost, ratio) {
                    return cost + Math.abs(Math.log(ratio / tileRatio));
                }, 0);
                var smallTileCost = Math.max(0, 108 - width / count) / 108 * 2;
                var heightCost = Math.abs(Math.log(naturalHeight / height)) * 0.75;
                var singleTileCost = count === 1 ? 0.9 : 0;
                var score = previous.score + cropCost + smallTileCost + heightCost + singleTileCost + 0.15;
                if (!best[end] || score < best[end].score) {
                    best[end] = { score: score, rows: previous.rows.concat([rowRatios.map(function (_, index) { return start + index; })]) };
                }
            }
        }
        return best[ratios.length].rows;
    }

    function getMediaLayout(attachments) {
        var ratios = attachments.map(mediaAspectRatio);
        var count = ratios.length;
        if (count <= 1) return { kind: 'single', ratios: ratios, positions: [{ column: 1, row: 1 }] };

        var isPanorama = ratios.some(function (ratio) { return ratio > 2; });
        var layoutWidth = Math.min(400, Math.max(200, (window.innerWidth || 464) - 64));
        if (isPanorama || count > 4) {
            return { kind: 'rows', ratios: ratios, rows: balancedMediaRows(ratios, layoutWidth) };
        }
        if (count === 2) {
            var widePair = ratios[0] > 1.2 && ratios[1] > 1.2;
            return {
                kind: widePair ? 'two-stack' : 'two-side',
                ratios: ratios,
                positions: [{ column: 1, row: 1 }, { column: widePair ? 1 : 2, row: widePair ? 2 : 1 }]
            };
        }
        if (count === 3) {
            var portraitFirst = ratios[0] < 0.8;
            return {
                kind: portraitFirst ? 'three-left' : 'three-top',
                ratios: ratios,
                positions: portraitFirst
                    ? [{ column: 1, row: 1, rowSpan: 2 }, { column: 2, row: 1 }, { column: 2, row: 2 }]
                    : [{ column: 1, row: 1, columnSpan: 2 }, { column: 1, row: 2 }, { column: 2, row: 2 }]
            };
        }
        var wideFirst = ratios[0] > 1.2;
        return {
            kind: wideFirst ? 'four-top' : 'four-left',
            ratios: ratios,
            positions: wideFirst
                ? [{ column: 1, row: 1, columnSpan: 3 }, { column: 1, row: 2 }, { column: 2, row: 2 }, { column: 3, row: 2 }]
                : [{ column: 1, row: 1, rowSpan: 3 }, { column: 2, row: 1 }, { column: 2, row: 2 }, { column: 2, row: 3 }]
        };
    }

    function renderStickers(stickers, container) {
        stickers.forEach(function (sticker) {
            var stickerFile = BF.files.getCachedFileUrl(sticker.fileId);
            var stickerUrl = (stickerFile && stickerFile.url) || (stickerFile && stickerFile.previewUrl) || sticker.previewUrl || '';
            var img = document.createElement('img');
            img.className = 'attach-sticker';
            img.src = stickerUrl;
            img.loading = 'lazy';
            BF.files.bindResilientMedia(img, sticker.fileId, false);
            img.addEventListener('click', function () {
                if (BF.stickerPack) BF.stickerPack.openByFile(sticker.fileId);
            });
            container.appendChild(img);
        });
    }

    function renderMediaTile(attachment, index, onMediaClick) {
        var fd = attachment.fileId ? BF.files.getCachedFileUrl(attachment.fileId) : null;
        var url = (fd && fd.url) || '';
        var preview = (fd && fd.previewUrl) || attachment.previewUrl || '';
        var source = attachment.localPreviewUrl || (attachment.type === 'VIDEO' ? url : preview || url);
        var item = document.createElement('div');
        item.className = 'attach-media-item' + (attachment.type === 'VIDEO' ? ' attach-media-video' : ' attach-media-image');
        item.dataset.fileId = attachment.fileId || '';
        item.dataset.mediaType = attachment.type;

        var media;
        if (attachment.type === 'VIDEO') {
            media = document.createElement('video');
            media.preload = 'metadata';
            media.playsInline = true;
            if (attachment.isPending) media.muted = true;
            if (preview && preview !== source) media.poster = preview;
            media.src = source;
            if (!attachment.isPending && attachment.fileId) BF.files.bindResilientMedia(media, attachment.fileId, false);
        } else {
            media = document.createElement('img');
            media.alt = attachment.fileName || '';
            media.src = source;
            if (!attachment.isPending) {
                media.loading = 'lazy';
                media.onerror = (function (img, fullUrl) { return function () { if (img.src !== fullUrl && fullUrl) img.src = fullUrl; }; })(media, url);
                if (attachment.fileId) BF.files.bindResilientMedia(media, attachment.fileId, true);
                markMediaPending(media);
            }
        }
        item.appendChild(media);

        if (attachment.isPending) {
            item.classList.add('is-uploading');
            item.dataset.uploadIndex = attachment.uploadIndex;
            item.appendChild(createCircularProgress(attachment.uploadProgress || 0));
        } else {
            if (attachment.type === 'VIDEO') {
                var overlay = document.createElement('div');
                overlay.className = 'video-play-overlay';
                overlay.innerHTML = '<span class="video-play-disc">' + BF.icons.html('play') + '</span>';
                item.appendChild(overlay);
            }
            item.addEventListener('click', function () {
                if (onMediaClick) onMediaClick(attachment.type === 'VIDEO' ? 'video' : 'image', url || preview, attachment.fileId);
            });
        }
        return item;
    }

    function mediaTracks(weights) {
        // A total below 1fr leaves part of the grid unused.
        var unit = Math.min.apply(null, weights);
        return weights.map(function (weight) { return 'minmax(0, ' + (weight / unit) + 'fr)'; }).join(' ');
    }

    function sumRatios(ratios) {
        return ratios.reduce(function (sum, ratio) { return sum + ratio; }, 0);
    }

    function sizeMediaGroup(grid, layout) {
        var ratios = layout.ratios.map(function (ratio) { return Math.max(0.5, Math.min(2, ratio)); });
        var rest = ratios.slice(1);
        var columns, rows, aspect;
        if (layout.kind === 'two-side') {
            columns = ratios;
            rows = [1];
            aspect = sumRatios(columns);
        } else if (layout.kind === 'two-stack') {
            columns = [1];
            rows = ratios.map(function (ratio) { return 1 / ratio; });
            aspect = 1 / sumRatios(rows);
        } else if (layout.kind === 'three-top' || layout.kind === 'four-top') {
            columns = rest;
            rows = [1 / ratios[0], 1 / sumRatios(rest)];
            aspect = 1 / sumRatios(rows);
        } else {
            // При одинаковой ширине правых плиток их высоты обратно пропорциональны формату.
            rows = rest.map(function (ratio) { return 1 / ratio; });
            columns = [ratios[0], 1 / sumRatios(rows)];
            aspect = sumRatios(columns);
        }
        grid.style.gridTemplateColumns = mediaTracks(columns);
        grid.style.gridTemplateRows = mediaTracks(rows);
        grid.style.aspectRatio = Math.max(0.75, Math.min(3, aspect)) + ' / 1';
    }

    function renderMediaGrid(media, container, onMediaClick) {
        var grid = document.createElement('div');
        var sizes = media.slice();
        var tiles = media.map(function (attachment, index) {
            return renderMediaTile(attachment, index, onMediaClick);
        });

        function arrange() {
            var layout = getMediaLayout(sizes);
            grid.className = 'attach-media-grid layout-' + layout.kind;
            if (layout.kind === 'single') {
                grid.dataset.mediaRatio = layout.ratios[0];
                grid.dataset.mediaNaturalWidth = Number(sizes[0].imageWidth) || 0;
                updateSingleMediaGridSize(grid);
                return;
            }
            if (layout.kind === 'rows') {
                grid.style.gridTemplateColumns = grid.style.gridTemplateRows = grid.style.aspectRatio = '';
                grid.replaceChildren();
                layout.rows.forEach(function (indices) {
                    var row = document.createElement('div');
                    var ratios = indices.map(function (index) { return Math.max(0.5, Math.min(3, layout.ratios[index])); });
                    row.className = 'attach-media-row';
                    row.style.gridTemplateColumns = mediaTracks(ratios);
                    row.style.aspectRatio = sumRatios(ratios) + ' / 1';
                    indices.forEach(function (index) {
                        tiles[index].style.gridColumn = tiles[index].style.gridRow = '';
                        row.appendChild(tiles[index]);
                    });
                    grid.appendChild(row);
                });
                return;
            }
            if (grid.children[0] !== tiles[0]) grid.replaceChildren.apply(grid, tiles);
            sizeMediaGroup(grid, layout);
            layout.positions.forEach(function (position, index) {
                var item = tiles[index];
                item.style.gridColumn = position.column + (position.columnSpan ? ' / span ' + position.columnSpan : '');
                item.style.gridRow = position.row + (position.rowSpan ? ' / span ' + position.rowSpan : '');
            });
        }

        if (media.length === 1) {
            bindSingleMediaResize();
            grid.appendChild(tiles[0]);
        }
        container.appendChild(grid);
        arrange();
        var scheduled = false;
        function scheduleLayout() {
            if (scheduled) return;
            scheduled = true;
            window.requestAnimationFrame(function () {
                scheduled = false;
                arrange();
            });
        }
        if (media.length === 1) scheduleLayout();
        media.forEach(function (attachment, index) {
            if (attachment.imageWidth > 0 && attachment.imageHeight > 0) return;
            var element = tiles[index].children[0];
            var event = attachment.type === 'VIDEO' ? 'loadedmetadata' : 'load';
            function readSize() {
                var width = element.naturalWidth || element.videoWidth;
                var height = element.naturalHeight || element.videoHeight;
                if (!(width > 0 && height > 0)) return;
                element.removeEventListener(event, readSize);
                sizes[index] = { type: attachment.type, imageWidth: width, imageHeight: height };
                scheduleLayout();
            }
            element.addEventListener(event, readSize);
            readSize();
        });
    }

    // Картинка, которая ещё грузится, прячется и плавно появляется над фоном контейнера. Готовая картинка
    // (например, из кеша браузера) остаётся видимой сразу. Класс снимается по первому load или error.
    function markMediaPending(img) {
        if (!img.getAttribute('src') || img.complete) return;
        img.classList.add('is-media-pending');
        var reveal = function () {
            img.classList.remove('is-media-pending');
            img.removeEventListener('load', reveal);
            img.removeEventListener('error', reveal);
        };
        img.addEventListener('load', reveal);
        img.addEventListener('error', reveal);
    }

    function createCircularProgress(percent) {
        var progress = normalizeProgress(percent);
        var wrap = document.createElement('div');
        wrap.className = 'upload-progress-circle';
        wrap.setAttribute('role', 'progressbar');
        wrap.setAttribute('aria-label', BF.i18n.t('file.uploading'));
        wrap.setAttribute('aria-valuemin', '0');
        wrap.setAttribute('aria-valuemax', '100');
        wrap.setAttribute('aria-valuenow', progress);
        wrap.innerHTML =
            '<svg viewBox="0 0 44 44" aria-hidden="true">' +
            '<circle class="upload-progress-track" cx="22" cy="22" r="18"></circle>' +
            '<circle class="upload-progress-value" cx="22" cy="22" r="18" pathLength="100"></circle>' +
            '</svg><span>' + Math.round(progress) + '%</span>';
        wrap.querySelector('.upload-progress-value').style.strokeDashoffset = String(100 - progress);
        return wrap;
    }

    function renderAudios(audios, container) {
        audios.forEach(function (a) {
            var fd = BF.files.getCachedFileUrl(a.fileId);
            var url = (fd && fd.url) || '';
            var isVoice = a.type === 'VOICE';

            var wrap = document.createElement('div');
            wrap.className = 'attach-audio';

            var playBtn = document.createElement('button');
            playBtn.type = 'button';
            playBtn.className = 'audio-play-btn';
            setPlayButtonState(playBtn, false);

            var info = document.createElement('div');
            info.className = 'audio-info';
            var progress = document.createElement('div');
            progress.className = 'audio-progress';
            var progressFill = document.createElement('div');
            progressFill.className = 'audio-progress-fill';
            progress.appendChild(progressFill);
            var meta = document.createElement('div');
            meta.className = 'audio-meta';
            var timeEl = document.createElement('span');
            timeEl.className = 'audio-time';
            timeEl.textContent = '0:00';
            var nameEl = document.createElement('span');
            nameEl.className = 'audio-name';
            function setAudioName(label) {
                nameEl.innerHTML = (isVoice ? BF.icons.html('voice') + ' ' : '') + u().escapeHtml(label);
            }
            setAudioName(isVoice ? BF.i18n.t('attachment.voice') : (a.fileName || BF.i18n.t('attachment.audio')));
            meta.appendChild(timeEl);
            meta.appendChild(nameEl);
            info.appendChild(progress);
            info.appendChild(meta);
            wrap.appendChild(playBtn);
            wrap.appendChild(info);

            var audio = new Audio(url);
            audio.preload = 'metadata';
            var refreshed = false;
            audio.addEventListener('error', function () {
                if (refreshed) {
                    playBtn.disabled = true;
                    playBtn.classList.add('bf-load-failed');
                    setAudioName(BF.i18n.t(isVoice ? 'attachment.voice.unavailable' : 'attachment.audio.unavailable'));
                    return;
                }
                refreshed = true;
                BF.files.refreshFileUrl(a.fileId).then(function (fd) {
                    var fresh = fd && (fd.url || fd.previewUrl);
                    if (fresh) audio.src = fresh;
                    else {
                        playBtn.disabled = true;
                        playBtn.classList.add('bf-load-failed');
                        setAudioName(BF.i18n.t(isVoice ? 'attachment.voice.unavailable' : 'attachment.audio.unavailable'));
                    }
                });
            });
            var item = { audio: audio, playBtn: playBtn, progressFill: progressFill, timeEl: timeEl };

            // webm \u0438\u0437 MediaRecorder \u043D\u0435 \u0441\u043E\u0434\u0435\u0440\u0436\u0438\u0442 Duration: \u0431\u0440\u0430\u0443\u0437\u0435\u0440 \u043E\u0442\u0434\u0430\u0451\u0442 Infinity, \u043F\u043E\u043A\u0430 \u043D\u0435 \u0434\u043E\u0447\u0438\u0442\u0430\u0435\u0442 \u0444\u0430\u0439\u043B.
            // \u041F\u0435\u0440\u0435\u043C\u043E\u0442\u043A\u0430 \u0432 \u043A\u043E\u043D\u0435\u0446 \u0437\u0430\u0441\u0442\u0430\u0432\u043B\u044F\u0435\u0442 \u0435\u0433\u043E \u0432\u044B\u0447\u0438\u0441\u043B\u0438\u0442\u044C \u0434\u043B\u0438\u0442\u0435\u043B\u044C\u043D\u043E\u0441\u0442\u044C, \u0437\u0430\u0442\u0435\u043C \u0432\u043E\u0437\u0432\u0440\u0430\u0449\u0430\u0435\u043C\u0441\u044F \u0432 \u043D\u0430\u0447\u0430\u043B\u043E.
            audio.addEventListener('loadedmetadata', function () {
                if (audio.duration !== Infinity) return;
                item.resolvingDuration = true;
                audio.currentTime = 1e101;
            });
            audio.addEventListener('durationchange', function () {
                if (!isFinite(audio.duration)) return;
                if (item.resolvingDuration) {
                    item.resolvingDuration = false;
                    audio.currentTime = 0;
                }
                if (audio.paused) timeEl.textContent = u().formatDuration(audio.duration);
            });
            audio.addEventListener('timeupdate', function () {
                if (item.resolvingDuration || (audio.paused && !audio.currentTime)) return;
                if (isFinite(audio.duration) && audio.duration > 0) {
                    progressFill.style.width = (audio.currentTime / audio.duration * 100) + '%';
                }
                timeEl.textContent = u().formatDuration(audio.currentTime);
            });
            audio.addEventListener('ended', function () {
                setPlayButtonState(playBtn, false);
                progressFill.style.width = '0%';
                timeEl.textContent = u().formatDuration(audio.duration);
                AudioPlayer.current = null;
            });
            progress.addEventListener('click', function (e) {
                var rect = progress.getBoundingClientRect();
                var ratio = (e.clientX - rect.left) / rect.width;
                if (isFinite(audio.duration) && audio.duration > 0) audio.currentTime = ratio * audio.duration;
            });
            playBtn.addEventListener('click', function () { AudioPlayer.toggle(item); });
            container.appendChild(wrap);
        });
    }

    function renderDocs(docs, container) {
        docs.forEach(function (a) {
            var fd = BF.files.getCachedFileUrl(a.fileId);
            var url = (fd && fd.url) || '';
            var link = document.createElement(a.isPending ? 'div' : 'a');
            link.className = 'attach-doc';
            if (a.isPending) {
                link.classList.add('is-uploading');
                link.dataset.uploadIndex = a.uploadIndex;
            } else {
                link.href = url;
                link.target = '_blank';
                link.rel = 'noopener';
                link.download = a.fileName || '';
                BF.files.bindResilientLink(link, a.fileId);
            }
            var progress = normalizeProgress(a.uploadProgress);
            link.innerHTML =
                '<span class="attach-doc-icon">' + u().docIcon() + '</span>' +
                '<div class="attach-doc-info">' +
                '<div class="attach-doc-name">' + u().escapeHtml(a.fileName || BF.i18n.t('attachment.file')) + '</div>' +
                (a.isPending
                    ? '<div class="attach-upload-progress" role="progressbar" aria-label="' + u().escapeHtml(BF.i18n.t('file.uploading')) + '" aria-valuemin="0" aria-valuemax="100" aria-valuenow="' + progress + '">' +
                      '<div class="attach-upload-progress-fill" style="width:' + progress + '%"></div></div>'
                    : '') +
                '<div class="attach-doc-size">' + u().formatFileSize(a.attachmentSize || 0) + '</div>' +
                '</div>';
            container.appendChild(link);
        });
    }

    function updateAttachmentProgress(messageId, attachmentIndex, percent) {
        var group = Array.prototype.find.call(document.querySelectorAll('.msg-group'), function (el) {
            return String(el.dataset.msgId) === String(messageId);
        });
        if (!group) return;

        var progress = Math.round(normalizeProgress(percent));
        var item = group.querySelector('[data-upload-index="' + attachmentIndex + '"]');
        if (!item) return;

        var circular = item.querySelector('.upload-progress-circle');
        if (circular) {
            circular.setAttribute('aria-valuenow', progress);
            circular.querySelector('.upload-progress-value').style.strokeDashoffset = String(100 - progress);
            circular.querySelector('span').textContent = progress + '%';
        }

        var linear = item.querySelector('.attach-upload-progress');
        if (linear) {
            linear.setAttribute('aria-valuenow', progress);
            linear.querySelector('.attach-upload-progress-fill').style.width = progress + '%';
        }
    }

    /**
     * Build a single message DOM element.
     * @param {Object} msg — mapped message object from BF.api
     * @param {number} myUserId
     * @param {Function} [getUserFn] — async function(userId) → user
     * @param {Function} [onMediaClick] — function(type, url, fileId)
     * @param {Object} [opts] — { onReplyClick: function(originalMessageId), groupedWithPrevious: boolean, showSenderAvatar: boolean, showSenderGutter: boolean }
     * @returns {Promise<HTMLElement>}
     */
    function buildMessageElement(msg, myUserId, getUserFn, onMediaClick, opts) {
        // Системные сообщения (kick, pin/unpin/unpin-all, и т.п.) — центрированная
        // таблетка без облачка, как в Telegram.
        if (msg.type === 2 || msg.type === 'SYSTEM') {
            var sys = document.createElement('div');
            sys.className = 'msg-group msg-system';
            sys.dataset.msgId = msg.id;
            var pill = document.createElement('span');
            pill.className = 'msg-system-pill';
            pill.textContent = (msg.content && msg.content.text) || '';
            sys.appendChild(pill);
            return Promise.resolve(sys);
        }

        var isOutgoing = msg.senderId === myUserId;
        var direction = isOutgoing ? 'outgoing' : 'incoming';
        var allAtts = (msg.content && msg.content.attachments) || [];
        var forwards = [];
        var mediaAtts = [];
        for (var i = 0; i < allAtts.length; i++) {
            if (normType(allAtts[i]) === 'FORWARDED_MESSAGE') {
                // Переслать можно несколько сообщений сразу — берём все, иначе часть пропадёт.
                if (allAtts[i].forwardedMessage) forwards.push(allAtts[i].forwardedMessage);
            } else {
                mediaAtts.push(allAtts[i]);
            }
        }
        forwards.sort(function (a, b) { return (a.order || 0) - (b.order || 0); });
        var fwd = forwards.length > 0;
        var _firstAtt = mediaAtts[0];
        var _firstAttType = _firstAtt ? normType(_firstAtt) : null;
        var isSticker = mediaAtts.length === 1 && _firstAttType === 'STICKER' && !fwd;

        // Ответ приходит явным полем. Раньше reply и forward различались догадкой «есть ли
        // оригинал среди загруженных», из-за чего ответ превращался в пересылку после прокрутки.
        var replyTo = msg.replyTo || null;

        var group = document.createElement('div');
        group.className = 'msg-group ' + direction + (opts && opts.groupedWithPrevious ? ' grouped-with-previous' : '');
        if (msg.isPending) group.classList.add('pending-send');
        if (msg.pendingState) group.classList.add('pending-' + msg.pendingState);
        if (!isOutgoing && opts && opts.showSenderGutter) group.classList.add('has-sender-gutter');
        group.dataset.msgId = msg.id;

        var promise = Promise.resolve();

        if (!isOutgoing && opts && opts.showSenderAvatar && getUserFn) {
            promise = getUserFn(msg.senderId).then(function (sender) {
                if (sender) {
                    var fullName = ((sender.firstName || '') + ' ' + (sender.lastName || '')).trim() || sender.username;
                    var avEl = document.createElement('span');
                    avEl.className = 'msg-sender-avatar';
                    avEl.dataset.senderName = fullName || BF.i18n.t('common.user');
                    avEl.setAttribute('aria-label', fullName || BF.i18n.t('common.user'));
                    var pic = sender.profilePicturePreview || sender.profilePicture;
                    if (pic) {
                        var img = document.createElement('img');
                        img.src = pic; img.alt = '';
                        markMediaPending(img);
                        avEl.appendChild(img);
                    } else {
                        avEl.textContent = (fullName || '?')[0].toUpperCase();
                    }
                    group.classList.add('has-sender-avatar');
                    group.appendChild(avEl);
                }
            });
        }

        return promise.then(function () {
            var bubble = document.createElement('div');
            var text = msg.content && msg.content.text;

            var hasImg = false, hasVideo = false, hasAudio = false, hasDoc = false;
            mediaAtts.forEach(function (a) {
                switch (normType(a)) {
                    case 'IMAGE': case 'GIF': hasImg = true; break;
                    case 'STICKER': break;
                    case 'VIDEO': hasVideo = true; break;
                    case 'AUDIO': case 'VOICE': hasAudio = true; break;
                    default: hasDoc = true; break;
                }
            });
            var hasImages = hasImg && !isSticker;
            var imageOnly = hasImages && !hasVideo && !hasAudio && !hasDoc && !text && !fwd;
            var videoOnly = hasVideo && !hasImg && !hasAudio && !hasDoc && !text && !fwd;
            var mediaOnly = (hasImg || hasVideo) && !hasAudio && !hasDoc && !text && !fwd;
            var videoWithText = hasVideo && !!text;
            var docsOnly = hasDoc && !hasImg && !hasVideo && !hasAudio && !fwd;
            bubble.className = 'msg-bubble ' + direction + (isSticker ? ' sticker' : '')
                + (hasImages ? ' has-images' : '')
                + (imageOnly ? ' image-only' : '')
                + (hasVideo ? ' has-videos' : '')
                + (videoOnly ? ' video-only' : '')
                + (mediaOnly ? ' media-only' : '')
                + (videoWithText ? ' video-with-text' : '')
                + (docsOnly ? ' docs-only' : '');
            if (mediaOnly) group.classList.add('has-media-only');

            if (replyTo) renderReplyQuote(replyTo, bubble, opts && opts.onReplyClick);
            for (var fi = 0; fi < forwards.length; fi++) {
                renderForwardedBlock(forwards[fi], bubble, onMediaClick);
            }

            if (mediaAtts.length > 0) renderAttachments(mediaAtts, bubble, onMediaClick);

            if (text) {
                var textEl = document.createElement('div');
                textEl.className = 'msg-text md';
                textEl.innerHTML = u().renderMarkdown(text);
                bubble.appendChild(textEl);
            }

            if (!isSticker) {
                if (msg.isPending && msg.pendingState) {
                    var pendingRow = document.createElement('div');
                    pendingRow.className = 'msg-pending-row';
                    var pendingLabel = document.createElement('span');
                    pendingLabel.className = 'msg-pending-label';
                    pendingLabel.textContent = BF.i18n.t('message.pending.' + msg.pendingState);
                    pendingRow.appendChild(pendingLabel);

                    var action = null;
                    if (msg.pendingState === 'uploading' && opts && opts.onPendingCancel) {
                        action = document.createElement('button');
                        action.textContent = BF.i18n.t('message.cancelUpload');
                        action.addEventListener('click', function () { opts.onPendingCancel(msg.id); });
                    } else if ((msg.pendingState === 'failed' || msg.pendingState === 'unknown' ||
                        msg.pendingState === 'processing' || msg.pendingState === 'waiting-file') &&
                        opts && opts.onPendingRetry) {
                        action = document.createElement('button');
                        action.textContent = BF.i18n.t('message.retry');
                        action.addEventListener('click', function () { opts.onPendingRetry(msg.id); });
                    }
                    if (action) {
                        action.type = 'button';
                        action.className = 'msg-pending-action';
                        pendingRow.appendChild(action);
                    }
                    bubble.appendChild(pendingRow);
                }

                var meta = document.createElement('div');
                meta.className = 'msg-meta' + (mediaOnly ? ' msg-img-overlay-meta' : '');
                if (msg.isEdited) {
                    var editedEl = document.createElement('span');
                    editedEl.className = 'msg-edited';
                    editedEl.textContent = BF.i18n.t('message.edited');
                    meta.appendChild(editedEl);
                }
                var timeEl = document.createElement('span');
                timeEl.className = 'msg-time';
                timeEl.textContent = u().formatTime(msg.sentAt);
                meta.appendChild(timeEl);
                if (isOutgoing) {
                    var statusEl = document.createElement('span');
                    statusEl.className = 'msg-status';
                    statusEl.dataset.msgId = msg.id;
                    var readCount = (msg.readBy || []).filter(function (id) { return id !== myUserId; }).length + (msg.federatedReadBy || []).length;
                    updateMessageStatus(statusEl, readCount > 0, !!msg.isPending);
                    meta.appendChild(statusEl);
                }
                bubble.appendChild(meta);
            }

            group.appendChild(bubble);
            return group;
        });
    }

    window.BF.messages = {
        buildMessageElement: buildMessageElement,
        updateMessageStatus: updateMessageStatus,
        updateAttachmentProgress: updateAttachmentProgress,
        renderAttachments: renderAttachments,
        getMediaLayout: getMediaLayout,
        renderForwardedBlock: renderForwardedBlock,
        renderReplyQuote: renderReplyQuote
    };
})();
