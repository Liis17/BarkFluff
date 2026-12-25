const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

class FakeElement {
    constructor(tagName) {
        this.tagName = tagName;
        this.style = {};
        this.dataset = {};
        this.children = [];
        this.listeners = {};
        this.classNames = new Set();
        this.classList = {
            add: (name) => this.classNames.add(name),
            toggle: (name, force) => (force ? this.classNames.add(name) : this.classNames.delete(name)),
            contains: (name) => this.classNames.has(name)
        };
    }

    set innerHTML(value) {
        this._html = value;
        this.children = [];
    }

    get innerHTML() {
        return this._html || '';
    }

    appendChild(child) {
        this.children.push(child);
        return child;
    }

    addEventListener(type, callback) {
        this.listeners[type] = callback;
    }
}

function createHarness() {
    const ids = [
        'attachOverlay',
        'attachDialogBody',
        'attachAsImages',
        'attachAsDocs',
        'attachConfirm',
        'attachCancel',
        'attachDialogClose',
        'attachModeToggle',
        'attachDialogSubtitle',
        'attachCaption',
        'attachLimitNotice'
    ];
    const elements = Object.fromEntries(ids.map((id) => [id, new FakeElement(id)]));
    const calls = [];
    const context = vm.createContext({
        BF: {
            icons: { element: (name) => ({ icon: name }) },
            i18n: {
                t: (key) => key,
                tp: (key, value) => `${key}:${value}`
            },
            utils: {
                openOverlay: () => calls.push('open'),
                closeOverlay: () => calls.push('close')
            }
        },
        document: {
            getElementById: (id) => elements[id],
            createElement: (tag) => new FakeElement(tag)
        },
        URL: {
            createObjectURL: (file) => `blob:${file.name}`,
            revokeObjectURL: (url) => calls.push(['revoke', url])
        },
        Promise
    });
    context.window = context;
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/attach.js'), 'utf8'), context);
    context.BF.attach.init();
    return { elements, calls, attach: context.BF.attach };
}

function file(name, type) {
    return { name, type, size: 100 };
}

async function test(name, fn) {
    await fn();
    console.log(`PASS: ${name}`);
}

async function main() {
    await test('photos, GIFs and videos default to one media set and documents remain a manual choice', async function () {
        const h = createHarness();
        let sent;
        h.attach.open([file('photo.png', 'image/png'), file('loop.gif', 'image/gif'), file('clip.mp4', 'video/mp4')], (...args) => {
            sent = args;
        });
        assert.equal(h.elements.attachAsImages.classList.contains('active'), true);
        assert.equal(h.elements.attachModeToggle.style.display, '');
        assert.equal(h.elements.attachDialogBody.children[0].children.length, 3);
        assert.equal(h.elements.attachDialogBody.children[0].children[2].children[0].tagName, 'video');

        h.elements.attachAsDocs.listeners.click();
        assert.equal(h.elements.attachAsDocs.classList.contains('active'), true);
        h.elements.attachConfirm.listeners.click();
        assert.equal(sent[1], true);
        assert.equal(sent[0].length, 3);
    });

    await test('a non-media file makes the entire set documents; removing the last one restores media', async function () {
        const h = createHarness();
        h.attach.open([file('photo.png', 'image/png'), file('clip.mp4', 'video/mp4'), file('notes.txt', 'text/plain')], () => {});
        assert.equal(h.elements.attachAsDocs.classList.contains('active'), true);
        assert.equal(h.elements.attachModeToggle.style.display, 'none');

        const docItem = h.elements.attachDialogBody.children[0].children[2];
        docItem.children[1].listeners.click({ stopPropagation() {} });
        assert.equal(h.elements.attachAsImages.classList.contains('active'), true);
        assert.equal(h.elements.attachModeToggle.style.display, '');
    });

    await test('eleven files are blocked before send and removing one enables the ten-file send', async function () {
        const h = createHarness();
        let sent = null;
        h.attach.open(Array.from({ length: 11 }, (_, index) => file(`photo-${index}.png`, 'image/png')), (...args) => {
            sent = args;
        });
        assert.equal(h.elements.attachConfirm.disabled, true);
        assert.equal(h.elements.attachLimitNotice.textContent, 'attach.limitExceeded');
        h.elements.attachConfirm.listeners.click();
        assert.equal(sent, null);

        const lastItem = h.elements.attachDialogBody.children[0].children[10];
        lastItem.children[1].listeners.click({ stopPropagation() {} });
        assert.equal(h.elements.attachConfirm.disabled, false);
        assert.equal(h.elements.attachLimitNotice.style.display, 'none');
        h.elements.attachConfirm.listeners.click();
        assert.equal(sent[0].length, 10);
        assert.equal(sent[1], false);
    });

    console.log('Attachment tests passed');
}

main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
});
