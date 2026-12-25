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
        this.attributes = {};
        this.listeners = {};
        this.complete = true;
        this._className = '';
        this.classList = {
            add: (name) => {
                if (!this.classList.contains(name)) this._className = `${this._className} ${name}`.trim();
            },
            remove: (name) => {
                this._className = this._className
                    .split(/\s+/)
                    .filter((item) => item && item !== name)
                    .join(' ');
            },
            contains: (name) => this._className.split(/\s+/).includes(name)
        };
    }

    set className(value) {
        this._className = value;
    }

    get className() {
        return this._className;
    }

    appendChild(child) {
        this.children.push(child);
        return child;
    }

    replaceChildren(...children) {
        this.children = children;
    }

    addEventListener(type, callback) {
        this.listeners[type] = callback;
    }

    removeEventListener(type) {
        delete this.listeners[type];
    }

    setAttribute(name, value) {
        this.attributes[name] = String(value);
    }

    getAttribute(name) {
        if (name === 'src') return this.src || null;
        return this.attributes[name] || null;
    }
}

function createHarness(innerWidth = 1200) {
    const BF = {
        files: {
            getCachedFileUrl: (id) => ({ url: `https://files.test/${id}`, previewUrl: `https://preview.test/${id}` }),
            bindResilientMedia() {}
        },
        icons: {
            html: () => '<svg></svg>',
            element: () => new FakeElement('span')
        },
        i18n: { t: (key) => key },
        utils: {
            renderMarkdown: (text) => text,
            formatTime: () => '12:34'
        }
    };
    const context = vm.createContext({
        BF,
        document: { createElement: (tag) => new FakeElement(tag) },
        Promise
    });
    context.window = context;
    context.innerWidth = innerWidth;
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/messages.js'), 'utf8'), context);
    return BF.messages;
}

function media(type, ratio, fileId) {
    return {
        type,
        fileId,
        imageWidth: Math.round(ratio * 1000),
        imageHeight: 1000
    };
}

function plain(value) {
    return JSON.parse(JSON.stringify(value));
}

async function test(name, fn) {
    await fn();
    console.log(`PASS: ${name}`);
}

async function main() {
    const messages = createHarness();
    await test('single image and video keep stable 4:3 and 16:9 fallback ratios', async function () {
        assert.deepEqual(plain(messages.getMediaLayout([{ type: 'IMAGE' }]).ratios), [4 / 3]);
        assert.deepEqual(plain(messages.getMediaLayout([{ type: 'VIDEO' }]).ratios), [16 / 9]);
    });

    await test('two media items stack only when both are wider than 1.2:1', async function () {
        assert.equal(messages.getMediaLayout([media('IMAGE', 1.2), media('VIDEO', 1.21)]).kind, 'two-side');
        assert.equal(messages.getMediaLayout([media('IMAGE', 1.21), media('VIDEO', 1.3)]).kind, 'two-stack');
    });

    await test('three items put a portrait first tile on the left only below 0.8:1', async function () {
        assert.equal(
            messages.getMediaLayout([media('IMAGE', 0.799), media('VIDEO', 1.5), media('GIF', 1)]).kind,
            'three-left'
        );
        assert.equal(
            messages.getMediaLayout([media('IMAGE', 0.8), media('VIDEO', 1.5), media('GIF', 1)]).kind,
            'three-top'
        );
    });

    await test('four items put a wide first tile on top only above 1.2:1', async function () {
        assert.equal(
            messages.getMediaLayout([media('IMAGE', 1.2), media('VIDEO', 1), media('GIF', 1), media('IMAGE', 1)]).kind,
            'four-left'
        );
        assert.equal(
            messages.getMediaLayout([media('IMAGE', 1.201), media('VIDEO', 1), media('GIF', 1), media('IMAGE', 1)])
                .kind,
            'four-top'
        );
    });

    await test('five through ten items get proportion-aware rows without changing attachment order', async function () {
        for (let count = 5; count <= 10; count++) {
            const layout = plain(
                messages.getMediaLayout(
                    Array.from({ length: count }, (_, index) =>
                        media(index % 2 ? 'VIDEO' : 'IMAGE', 0.55 + (index % 4) * 0.7)
                    )
                )
            );
            assert.equal(layout.kind, 'rows');
            assert.deepEqual(
                layout.rows.flat(),
                Array.from({ length: count }, (_, index) => index)
            );
            assert.ok(layout.rows.every((row) => row.length >= 1 && row.length <= 3));
            assert.ok(layout.rows.length < count, `${count} items should not become one full-width row per item`);
        }
    });

    await test('a panorama wider than 2:1 uses proportion-aware rows at any multi-item count', async function () {
        const layout = messages.getMediaLayout([media('IMAGE', 2.01), media('VIDEO', 1.6), media('GIF', 0.7)]);
        assert.equal(layout.kind, 'rows');
        assert.deepEqual(plain(layout.rows.flat()), [0, 1, 2]);
    });

    await test('mixed image, video and GIF tiles render in their original order with overlay metadata', async function () {
        const clicks = [];
        const group = await messages.buildMessageElement(
            {
                id: 17,
                senderId: 1,
                sentAt: 100,
                readBy: [],
                content: {
                    text: '',
                    attachments: [
                        media('IMAGE', 0.6, 'image-1'),
                        media('VIDEO', 1.7, 'video-2'),
                        media('GIF', 1.1, 'gif-3')
                    ]
                }
            },
            1,
            null,
            (kind, url, fileId) => clicks.push([kind, url, fileId]),
            {}
        );
        const bubble = group.children[0];
        const attachmentBlock = bubble.children.find((child) => child.className === 'msg-attachments');
        const grid = attachmentBlock.children[0];
        assert.equal(grid.className, 'attach-media-grid layout-three-left');
        assert.deepEqual(
            grid.children.map((item) => [item.dataset.fileId, item.dataset.mediaType]),
            [
                ['image-1', 'IMAGE'],
                ['video-2', 'VIDEO'],
                ['gif-3', 'GIF']
            ]
        );
        assert.equal(grid.children[1].children[0].src, 'https://files.test/video-2');
        assert.equal(grid.children[1].children[0].poster, 'https://preview.test/video-2');
        const metadata = bubble.children.find((child) => child.className.includes('msg-img-overlay-meta'));
        assert.ok(bubble.className.includes('media-only'));
        assert.ok(metadata, 'time and status stay over a mixed media grid without a caption');
        grid.children[1].listeners.click();
        assert.deepEqual(clicks, [['video', 'https://files.test/video-2', 'video-2']]);
    });

    await test('single portrait media is capped by the mobile width and uses the single-item box', async function () {
        const mobile = createHarness(390);
        const bubble = new FakeElement('div');
        mobile.renderAttachments([media('IMAGE', 0.3, 'portrait')], bubble, () => {});
        const grid = bubble.children[0].children[0];
        assert.equal(grid.className, 'attach-media-grid layout-single');
        const portraitWidthLimit = (390 - 64) * 0.7;
        assert.ok(parseFloat(grid.style.width) <= portraitWidthLimit);
        assert.equal(grid.style.height, 'auto');
        const [ratioWidth, ratioHeight] = grid.style.aspectRatio.split(' / ').map(Number);
        assert.ok(Math.abs(ratioWidth / ratioHeight - 0.3) < 0.01);
        assert.ok(ratioHeight >= 120);
        assert.ok(ratioHeight <= portraitWidthLimit + 100);
    });

    console.log('Message media layout tests passed');
}

main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
});
