const assert = require('node:assert/strict');
const { buildSshComposeCommand } = require('../../../Backend/Barkfluff.AdminPanel/Pages/v2/assets/ssh-sessions.js');

const server = {
    canConnect: true,
    projectName: 'barkfluff-prod',
    projectDirectory: "/srv/bark'fluff",
    composeFiles: ['compose.yml', 'overlays/lognara.yml']
};

assert.equal(
    buildSshComposeCommand(server, 'config --services'),
    "docker compose --project-name 'barkfluff-prod' --project-directory '/srv/bark'\\''fluff' -f '/srv/bark'\\''fluff/compose.yml' -f '/srv/bark'\\''fluff/overlays/lognara.yml' config --services"
);
assert.throws(() => buildSshComposeCommand({ ...server, canConnect: false }, 'ps'), /SSH-проект недоступен/);
assert.throws(() => buildSshComposeCommand({ ...server, composeFiles: [] }, 'ps'), /Настройте Compose-проект/);

console.log('PASS: Compose presets quote the configured project and every file');
