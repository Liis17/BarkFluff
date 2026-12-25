(function () {
    'use strict';
    window.BF = window.BF || {};
    var overlay, body, btnImages, btnDocs, btnConfirm, btnCancel, btnClose;
    var modeToggle, subtitle, captionInput, limitNotice;
    var currentFiles = [];
    var mode = 'media';
    var onSendCallback = null;
    var MAX_ATTACHMENTS = 10;

    function init() {
        overlay = document.getElementById('attachOverlay');
        body = document.getElementById('attachDialogBody');
        btnImages = document.getElementById('attachAsImages');
        btnDocs = document.getElementById('attachAsDocs');
        btnConfirm = document.getElementById('attachConfirm');
        btnCancel = document.getElementById('attachCancel');
        btnClose = document.getElementById('attachDialogClose');
        modeToggle = document.getElementById('attachModeToggle');
        subtitle = document.getElementById('attachDialogSubtitle');
        captionInput = document.getElementById('attachCaption');
        limitNotice = document.getElementById('attachLimitNotice');
        btnClose.addEventListener('click', close);
        btnCancel.addEventListener('click', close);
        overlay.addEventListener('click', function (e) { if (e.target === overlay) close(); });
        btnImages.addEventListener('click', function () { setMode('media'); render(); });
        btnDocs.addEventListener('click', function () { setMode('docs'); render(); });
        btnConfirm.addEventListener('click', submit);
        captionInput.addEventListener('input', autosizeCaption);
        captionInput.addEventListener('keydown', function (e) {
            if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); submit(); }
            if (e.key === 'Escape') { e.preventDefault(); close(); }
        });
    }

    var IMAGE_EXTS = ['jpg','jpeg','png','gif','webp','bmp','avif','heic','heif','tiff','tif','svg','ico'];
    var VIDEO_EXTS = ['mp4','mov','avi','mkv','webm','m4v'];
    function isImageFile(f) {
        if (f.type && f.type.startsWith('image/')) return true;
        var ext = (f.name || '').split('.').pop().toLowerCase();
        return IMAGE_EXTS.indexOf(ext) !== -1;
    }

    function isVideoFile(f) {
        if (f.type && f.type.startsWith('video/')) return true;
        var ext = (f.name || '').split('.').pop().toLowerCase();
        return VIDEO_EXTS.indexOf(ext) !== -1;
    }

    function canSendAsMedia() {
        return currentFiles.length > 0 && currentFiles.every(function (item) { return item.isMedia; });
    }

    function updateControls() {
        var mediaAllowed = canSendAsMedia();
        btnImages.style.display = mediaAllowed ? '' : 'none';
        btnDocs.style.display = mediaAllowed ? '' : 'none';
        modeToggle.style.display = mediaAllowed ? '' : 'none';
        limitNotice.style.display = currentFiles.length > MAX_ATTACHMENTS ? '' : 'none';
        limitNotice.textContent = currentFiles.length > MAX_ATTACHMENTS ? BF.i18n.t('attach.limitExceeded') : '';
        btnConfirm.disabled = currentFiles.length > MAX_ATTACHMENTS;
        if (!mediaAllowed) mode = 'docs';
        setMode(mode);
    }

    function formatSize(bytes) {
        if (bytes < 1024) return BF.i18n.t('unit.bytes', { value: bytes });
        if (bytes < 1024 * 1024) return BF.i18n.t('unit.kb', { value: (bytes / 1024).toFixed(1) });
        if (bytes < 1024 * 1024 * 1024) return BF.i18n.t('unit.mb', { value: (bytes / 1024 / 1024).toFixed(1) });
        return BF.i18n.t('unit.gb', { value: (bytes / 1024 / 1024 / 1024).toFixed(2) });
    }

    function open(files, onSend, prefillText) {
        onSendCallback = onSend;
        currentFiles = Array.from(files).map(function (f) {
            var isImage = isImageFile(f);
            var isVideo = isVideoFile(f);
            return { file: f, isImage: isImage, isVideo: isVideo, isMedia: isImage || isVideo, previewUrl: null };
        });
        mode = canSendAsMedia() ? 'media' : 'docs';
        captionInput.value = prefillText || '';
        autosizeCaption();
        render();
        BF.utils.openOverlay(overlay, { focus: captionInput });
    }

    function close() {
        BF.utils.closeOverlay(overlay);
        currentFiles.forEach(function (f) { if (f.previewUrl) URL.revokeObjectURL(f.previewUrl); });
        currentFiles = [];
        captionInput.value = '';
        captionInput.style.height = 'auto';
        btnConfirm.disabled = false;
        limitNotice.style.display = 'none';
        limitNotice.textContent = '';
        onSendCallback = null;
    }

    function setMode(m) {
        if (m === 'media' && !canSendAsMedia()) m = 'docs';
        mode = m;
        btnImages.classList.toggle('active', m === 'media');
        btnDocs.classList.toggle('active', m === 'docs');
    }

    function updateSubtitle() {
        subtitle.textContent = BF.i18n.tp('attach.fileCount', currentFiles.length);
    }

    function autosizeCaption() {
        captionInput.style.height = 'auto';
        captionInput.style.height = Math.min(captionInput.scrollHeight, 140) + 'px';
    }

    function buildRemoveButton(item) {
        var rm = document.createElement('button');
        rm.className = 'attach-remove';
        rm.type = 'button';
        rm.title = BF.i18n.t('common.delete');
        rm.textContent = '\xd7';
        rm.addEventListener('click', function (e) {
            e.stopPropagation();
            var hadNonMedia = currentFiles.some(function (f) { return !f.isMedia; });
            // Вычисляем актуальный индекс в момент клика, а не захваченный
            // (splice сдвигает массив после первого удаления).
            var actualIdx = currentFiles.indexOf(item);
            if (actualIdx !== -1) {
                if (item.previewUrl) URL.revokeObjectURL(item.previewUrl);
                currentFiles.splice(actualIdx, 1);
            }
            if (currentFiles.length === 0) { close(); return; }
            var hasNonMedia = currentFiles.some(function (f) { return !f.isMedia; });
            if (hasNonMedia) mode = 'docs';
            else if (hadNonMedia) mode = 'media';
            render();
        });
        return rm;
    }

    function render() {
        body.innerHTML = '';
        updateSubtitle();
        updateControls();
        var asGrid = mode === 'media';
        var container = document.createElement('div');
        container.className = asGrid ? 'attach-grid' : 'attach-list';
        currentFiles.forEach(function (item) {
            var div = document.createElement('div');
            div.className = 'attach-preview-item';
            if (asGrid && item.isMedia) {
                if (!item.previewUrl) item.previewUrl = URL.createObjectURL(item.file);
                var preview;
                if (item.isVideo) {
                    preview = document.createElement('video');
                    preview.src = item.previewUrl;
                    preview.preload = 'metadata';
                    preview.muted = true;
                    preview.playsInline = true;
                    preview.className = 'attach-preview-video';
                } else {
                    preview = document.createElement('img');
                    preview.src = item.previewUrl;
                    preview.alt = item.file.name;
                    preview.style.cursor = 'pointer';
                    preview.title = BF.i18n.t('common.edit');
                    preview.addEventListener('click', function (e) {
                        e.stopPropagation();
                        if (!window.BF.imageEditor) return;
                        BF.imageEditor.open(item.file, function (newFile) {
                            if (!newFile) return;
                            if (item.previewUrl) { URL.revokeObjectURL(item.previewUrl); item.previewUrl = null; }
                            item.file = newFile;
                            item.isImage = true;
                            item.isMedia = true;
                            render();
                        });
                    });
                }
                div.appendChild(preview);
            } else {
                var row = document.createElement('div');
                row.className = 'attach-doc-row';
                var icon = document.createElement('div');
                icon.className = 'attach-doc-icon';
                icon.appendChild(BF.icons.element('document'));
                var info = document.createElement('div');
                info.className = 'attach-doc-info';
                var nm = document.createElement('div');
                nm.className = 'attach-doc-name';
                nm.textContent = item.file.name;
                nm.title = item.file.name;
                var sz = document.createElement('div');
                sz.className = 'attach-doc-size';
                sz.textContent = formatSize(item.file.size);
                info.appendChild(nm);
                info.appendChild(sz);
                row.appendChild(icon);
                row.appendChild(info);
                div.appendChild(row);
            }
            div.appendChild(buildRemoveButton(item));
            container.appendChild(div);
        });
        body.appendChild(container);
        setMode(mode);
    }

    function submit() {
        if (currentFiles.length === 0 || currentFiles.length > MAX_ATTACHMENTS) return;
        btnConfirm.disabled = true;
        var asDocuments = mode === 'docs';
        var caption = captionInput.value.trim();
        // Оригинальные файлы отправляются без клиентской конвертации:
        // canvas.drawImage теряет ICC-профили → оранжевый/жёлтый сдвиг цвета.
        // Конвертация (JPEG 85%, ресайз) выполняется сервером (ImageSharp), как в AdminPanel.
        var outFiles = currentFiles.map(function (item) { return item.file; });
        var cb = onSendCallback;
        close();
        if (cb) cb(outFiles, asDocuments, caption);
    }

    window.BF.attach = { init: init, open: open };
})();
