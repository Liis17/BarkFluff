(function (global) {
    'use strict';

    function shellQuote(value) {
        return `'${String(value).replace(/'/g, `'\\''`)}'`;
    }

    function buildSshComposeCommand(server, operation) {
        if (!server || !server.canConnect)
            throw new Error('SSH-проект недоступен');
        if (!server.projectName || !server.projectDirectory || !Array.isArray(server.composeFiles) || server.composeFiles.length === 0)
            throw new Error('Настройте Compose-проект');

        const directory = server.projectDirectory.replace(/\/+$/, '');
        const files = server.composeFiles.map(file => ` -f ${shellQuote(`${directory}/${file}`)}`).join('');
        return `docker compose --project-name ${shellQuote(server.projectName)} --project-directory ${shellQuote(server.projectDirectory)}${files} ${operation}`;
    }

    class SshSessionRegistry {
        constructor() {
            this.sessions = new Map();
            this.activeId = null;
            this.nextId = 1;
        }

        create(serverId, serverName, initialCommands = null, title = serverName) {
            const id = `ssh-session-${this.nextId++}`;
            const session = { id, serverId, serverName, title, initialCommands, socket: null, ready: false, status: 'Подключение…' };
            this.sessions.set(id, session);
            this.activeId = id;
            return session;
        }

        get(id) { return this.sessions.get(id) || null; }
        get active() { return this.get(this.activeId); }
        list() { return [...this.sessions.values()]; }

        activate(id) {
            if (!this.sessions.has(id)) return false;
            this.activeId = id;
            return true;
        }

        remove(id) {
            if (!this.sessions.delete(id)) return false;
            if (this.activeId === id)
                this.activeId = this.sessions.keys().next().value || null;
            return true;
        }

        clear() {
            const removed = this.list();
            this.sessions.clear();
            this.activeId = null;
            return removed;
        }
    }

    global.SshSessionRegistry = SshSessionRegistry;
    global.buildSshComposeCommand = buildSshComposeCommand;
    if (typeof module !== 'undefined' && module.exports)
        module.exports = { SshSessionRegistry, buildSshComposeCommand };
})(typeof window !== 'undefined' ? window : globalThis);
