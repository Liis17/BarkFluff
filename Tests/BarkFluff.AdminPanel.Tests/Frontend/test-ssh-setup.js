const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const page = fs.readFileSync(path.join(__dirname, '../../../Backend/Barkfluff.AdminPanel/Pages/v2/services.html'), 'utf8');
const elements = {};
for (const [, id] of page.matchAll(/id="([^"]+)"/g)) {
    elements[id] = { style: {}, classList: { add() {}, remove() {} } };
}
const requests = [];
const context = {
    document: { getElementById: id => elements[id] },
    window: { addEventListener() {} },
    requestAnimationFrame: callback => callback(),
    SshSessionRegistry: class {},
    Option: class { constructor(text, value) { this.text = text; this.value = value; } },
    BF: {
        requireAuth: () => false,
        request: async (url, options) => {
            requests.push([url, JSON.parse(options.body)]);
            if (url.endsWith('/key')) return { fingerprint: 'test-key' };
            if (url.endsWith('/projects')) return ['one', 'two'].map(projectName =>
                ({ projectName, projectDirectory: '/srv/' + projectName, composeFiles: ['compose.yaml'] }));
        }
    }
};
const select = elements.serverProject;
select.replaceChildren = () => { select.options = []; };
select.add = option => select.options.push(option);
vm.runInNewContext(page.split('<script>')[1].split('</script>')[0], context);
context.loadServers = async () => {};
const submit = () => context.saveServer({ preventDefault() {} });

async function test() {
    context.openServerDialog();
    elements.serverName.value = 'Node';
    elements.serverUsername.value = 'admin';
    elements.serverPassword.value = 'secret';
    elements.serverHost.value = 'first';
    const pending = submit();
    elements.serverHost.value = 'second';
    elements.serverHost.oninput();
    await pending;
    assert.equal(elements.serverTrust.hidden, true);
    await submit();
    assert.equal(elements.serverTrust.hidden, false);
    assert.equal(requests.length, 2);
    for (const [url, body] of requests) {
        assert.equal(url, '/api/remote/servers/key');
        assert.ok(!('password' in body));
    }
    await submit();
    assert.equal(requests[2][1].hostKeyFingerprint, 'test-key');
    assert.equal(select.options[0].value, '');
    assert.equal(select.required, true);
    select.value = '1';
    await submit();
    assert.equal(requests[3][0], '/api/remote/servers');
    assert.equal(requests[3][1].projectDirectory, '/srv/two');
    assert.equal(elements.serverPassword.value, '');
    context.openServerDialog({ ...requests[3][1], id: 'saved', hostKeyFingerprint: 'old-key',
        canConnect: true, isPasswordConfigured: true });
    elements.serverPassword.focus = () => {};
    elements.renewServerKey.onclick();
    assert.equal(elements.serverPassword.required, true);
    elements.serverPassword.value = 'new-password';
    await submit();
    assert.equal(requests[4][0], '/api/remote/servers/key');
    assert.match(elements.serverTrust.textContent, /old-key.*test-key/);
    assert.equal(requests.length, 5);
    context.setProjects(['base.yml', 'setup.yml'].map(file =>
        ({ projectName: 'node', projectDirectory: '/srv/node', composeFiles: [file] })));
    assert.match(select.options[1].text, /base.yml/);
    assert.match(select.options[2].text, /setup.yml/);
    console.log('PASS: SSH trust, stale responses and Compose selection');
}
test().catch(error => { console.error(error); process.exitCode = 1; });
