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

    getBoundingClientRect() {
        return { width: parseFloat(this.style.width) || 0, height: parseFloat(this.style.height) || 0 };
    }

    get offsetWidth() {
        return parseFloat(this.style.width) || 0;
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
    const elements = [];
    const listeners = {};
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
        document: {
            createElement: (tag) => {
                const element = new FakeElement(tag);
                elements.push(element);
                return element;
            },
            querySelectorAll: () =>
                elements.filter((element) => element.className.includes('attach-media-grid layout-single'))
        },
        Promise
    });
    context.window = context;
    context.innerWidth = innerWidth;
    context.addEventListener = (type, callback) => {
        listeners[type] = callback;
    };
    context.requestAnimationFrame = (callback) => {
        callback();
    };
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/messages.js'), 'utf8'), context);
    BF.messages.__testResize = () => listeners.resize && listeners.resize();
    BF.messages.__testSetWidth = (width) => {
        context.innerWidth = width;
    };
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

    await test('two side-by-side items share one row without a diagonal gap', async function () {
        const bubble = new FakeElement('div');
        messages.renderAttachments([media('IMAGE', 1.2, 'image-1'), media('VIDEO', 1.21, 'video-2')], bubble, () => {});
        const grid = bubble.children[0].children[0];
        assert.equal(grid.style.gridTemplateRows, 'minmax(0, 1fr)');
        assert.deepEqual(
            grid.children.map((item) => [item.style.gridColumn, item.style.gridRow]),
            [
                ['1', '1'],
                ['2', '1']
            ]
        );
        assert.deepEqual(
            grid.children.map((item) => item.dataset.fileId),
            ['image-1', 'video-2']
        );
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

    await test('three non-portrait items put the first tile across the top and two tiles below', async function () {
        const bubble = new FakeElement('div');
        messages.renderAttachments(
            [media('IMAGE', 0.8, 'image-1'), media('VIDEO', 1.5, 'video-2'), media('GIF', 1, 'gif-3')],
            bubble,
            () => {}
        );
        const grid = bubble.children[0].children[0];
        assert.deepEqual(
            grid.children.map((item) => [item.style.gridColumn, item.style.gridRow]),
            [
                ['1 / span 2', '1'],
                ['1', '2'],
                ['2', '2']
            ]
        );
        assert.equal(grid.children.length, 3);
        assert.deepEqual(
            grid.children.map((item) => item.dataset.fileId),
            ['image-1', 'video-2', 'gif-3']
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
        assert.ok(group.classList.contains('has-media-only'));
        assert.ok(metadata, 'time and status stay over a mixed media grid without a caption');
        grid.children[1].listeners.click();
        assert.deepEqual(clicks, [['video', 'https://files.test/video-2', 'video-2']]);
    });

    await test('missing dimensions are replaced by the loaded photo or video proportions', async function () {
        for (const type of ['IMAGE', 'VIDEO']) {
            const bubble = new FakeElement('div');
            messages.renderAttachments([{ type, fileId: 'old' }], bubble, () => {});
            const grid = bubble.children[0].children[0];
            const tile = grid.children[0];
            const element = tile.children[0];
            if (type === 'IMAGE') {
                Object.assign(element, { naturalWidth: 750, naturalHeight: 1000 });
                element.listeners.load();
            } else {
                Object.assign(element, { videoWidth: 900, videoHeight: 1600 });
                element.listeners.loadedmetadata();
            }
            assert.equal(grid.children[0], tile);
            assert.equal(
                parseFloat(grid.style.width) / parseFloat(grid.style.height),
                type === 'IMAGE' ? 0.75 : 0.5625
            );
        }
    });

    await test('three landscape photos give the top photo twice the height of the bottom row', async function () {
        const bubble = new FakeElement('div');
        messages.renderAttachments(
            [1, 2, 3].map((id) => media('IMAGE', 1.6, id)),
            bubble,
            () => {}
        );
        const grid = bubble.children[0].children[0];
        const weights = Array.from(grid.style.gridTemplateRows.matchAll(/([\d.]+)fr/g), (m) => Number(m[1]));
        assert.equal(weights[0] / weights[1], 2);
        assert.ok(weights[0] + weights[1] >= 1, 'the tracks must fill the whole grid');
        assert.ok(Math.abs(parseFloat(grid.style.aspectRatio) - 1.6 / 1.5) < 0.001);
    });

    await test('a late portrait preview changes the layout without replacing any tiles', async function () {
        const bubble = new FakeElement('div');
        const first = { type: 'IMAGE', fileId: 'old' };
        messages.renderAttachments([first, media('IMAGE', 1.5), media('VIDEO', 1.5)], bubble, () => {});
        const grid = bubble.children[0].children[0];
        const tiles = grid.children.slice();
        const photo = tiles[0].children[0];
        assert.equal(tiles[0].style.gridColumn, '1 / span 2');
        Object.assign(photo, { naturalWidth: 450, naturalHeight: 800 });
        photo.listeners.load();
        assert.equal(tiles[0].style.gridRow, '1 / span 2');
        tiles.forEach((tile, i) => assert.equal(grid.children[i], tile));
        assert.equal(first.imageWidth, undefined);
    });

    await test('single portrait media is capped by the mobile width and uses the single-item box', async function () {
        const mobile = createHarness(390);
        const bubble = new FakeElement('div');
        mobile.renderAttachments([media('IMAGE', 0.3, 'portrait')], bubble, () => {});
        const grid = bubble.children[0].children[0];
        assert.equal(grid.className, 'attach-media-grid layout-single');
        const portraitWidthLimit = (390 - 64) * 0.7;
        const width = parseFloat(grid.style.width);
        const height = parseFloat(grid.style.height);
        assert.ok(width <= portraitWidthLimit);
        assert.ok(Math.abs(width / height - 0.3) < 0.001);
        assert.ok(height >= 120);
        assert.ok(height <= portraitWidthLimit + 100);
        mobile.__testSetWidth(800);
        mobile.__testResize();
        assert.equal(parseFloat(grid.style.width), 114);
        assert.equal(parseFloat(grid.style.height), 380);
    });

    console.log('Message media layout tests passed');
}

main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
});
