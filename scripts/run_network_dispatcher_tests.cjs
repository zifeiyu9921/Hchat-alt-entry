const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { execFileSync } = require('node:child_process');

const root = path.resolve(__dirname, '..');
const output = fs.mkdtempSync(path.join(os.tmpdir(), 'hchat-network-dispatcher-'));
const options = { cwd: root, stdio: 'inherit', timeout: 60000 };
try {
    const fixtures = 'scripts/tests/network_dispatcher';
    execFileSync(process.env.JAVAC || 'javac', ['-encoding', 'UTF-8', '-d', output,
        'scripts/tests/hook_registry/XposedInterface.java',
        'scripts/tests/redpacket_silent/Looper.java',
        'app/src/main/java/h/Hchat/hooks/api/net/WeChatNetworkDispatcher.java',
        ...fs.readdirSync(path.join(root, fixtures)).filter(name => name.endsWith('.java'))
            .map(name => path.join(fixtures, name))], options);
    execFileSync(process.env.JAVA || 'java', ['-cp', output,
        'h.Hchat.hooks.api.net.DispatcherRegression'], options);
} finally {
    fs.rmSync(output, { recursive: true, force: true });
}
