const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../../..');
const page = fs.readFileSync(path.join(root, 'Backend/Barkfluff.AdminPanel/Pages/v2/services.html'), 'utf8');
const endpoint = fs.readFileSync(path.join(root, 'Backend/Barkfluff.AdminPanel/Endpoints/RemoteDockerEndpoints.cs'), 'utf8');
const service = fs.readFileSync(path.join(root, 'Backend/Barkfluff.AdminPanel/Services/RemoteDockerService.cs'), 'utf8');

assert.match(page, /const sessions = new SshSessionRegistry\(\)/);
assert.match(page, /role="tablist" aria-label="Открытые SSH-сессии"/);
assert.match(page, /Новая SSH-сессия/);
assert.match(page, /buildSshComposeCommand\(server, preset\.operation\)/);
assert.doesNotMatch(page, /\/api\/docker/);
assert.match(endpoint, /RequireStepUp\(StepUpActions\.RemoteComposeAction/);
assert.match(endpoint, /RequireStepUp\(StepUpActions\.RemoteConsole/);
assert.doesNotMatch(endpoint, /MapGroup\("\/api\/docker"\)/);
assert.match(service, /request\.Username\.Trim\(\), "root"/);
assert.match(service, /BuildComposeCommand\(server, "config --services"\)/);
assert.match(service, /Сервис не найден в настроенном Compose-проекте/);
assert.doesNotMatch(service, /docker\.sock|IDockerCommandRunner|DockerCommandRunner/);

console.log('PASS: services use independent SSH sessions, project-scoped actions and step-up');
