// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// The three H2 classes we changed (backend/src/main/java/org/h2/mvstore, dev-board#3130, UPSTREAM.md §9)
// have to end up inside lib/h2-<version>.jar: the installed app runs `-cp lib/*<sep>app.jar`
// (backend-service.js javaLaunchArgs), so the copy in lib/ is the one that loads, on every system.
//
// Check a finished app (needs a JDK in JAVA_HOME to compile the probe; runs on the app's own Java):
//   node scripts/patched-h2.js <resources dir with backend/ and jre/>

const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFileSync } = require('child_process');

// The patched sources are based on exactly this version. Upgrading H2 means redoing the patch first (UPSTREAM.md §9).
const H2_JAR = 'h2-2.3.232.jar';
const PATCHED = ['org/h2/mvstore/MVMap.class', 'org/h2/mvstore/MVStore.class', 'org/h2/mvstore/RandomAccessStore.class'];

function classFiles(dir, base = dir) {
    return fs.readdirSync(dir, { withFileTypes: true }).flatMap((d) => d.isDirectory()
        ? classFiles(path.join(dir, d.name), base)
        : [path.relative(base, path.join(dir, d.name)).split(path.sep).join('/')]);
}

/** Move the compiled org/h2 classes from classesDir into lib/h2-<version>.jar and prove they are in it. */
function patchH2Jar({ libDir, classesDir, jarTool }) {
    const h2Jars = fs.readdirSync(libDir).filter((n) => /^h2-.*\.jar$/.test(n));
    if (h2Jars.length !== 1 || h2Jars[0] !== H2_JAR) {
        throw new Error(`lib/ has ${h2Jars.join(', ') || 'no h2 jar'}, but backend/src/main/java/org/h2 is patched for ${H2_JAR}: `
            + 'redo the patch for this version first (UPSTREAM.md §9)');
    }
    const h2Dir = path.join(classesDir, 'org', 'h2');
    const files = fs.existsSync(h2Dir) ? classFiles(h2Dir).map((f) => 'org/h2/' + f) : [];
    const missing = PATCHED.filter((f) => !files.includes(f));
    if (missing.length) throw new Error(`the backend jar has no patched H2 classes: ${missing.join(', ')}`);

    const jar = path.join(libDir, H2_JAR);
    execFileSync(jarTool, ['-u', '-f', jar, ...files.flatMap((f) => ['-C', classesDir, f])], { stdio: 'inherit' });
    const check = fs.mkdtempSync(path.join(path.dirname(classesDir), 'h2-check-'));
    execFileSync(jarTool, ['-x', '-f', jar, ...files], { cwd: check });
    const wrong = files.filter((f) => !fs.existsSync(path.join(check, f))
        || !fs.readFileSync(path.join(check, f)).equals(fs.readFileSync(path.join(classesDir, f))));
    fs.rmSync(check, { recursive: true, force: true });
    if (wrong.length) throw new Error(`${H2_JAR} does not hold the patched classes: ${wrong.join(', ')}`);
    // app.jar must not hold a second copy (backend-cds.js shadowedClasses).
    fs.rmSync(h2Dir, { recursive: true, force: true });
    return files;
}

const PROBE = `
public class H2PatchProbe {
    public static void main(String[] a) throws Exception {
        for (String n : new String[] {"org.h2.mvstore.MVStore", "org.h2.mvstore.MVMap", "org.h2.mvstore.RandomAccessStore"}) {
            Class<?> c = Class.forName(n);
            System.out.println(n + " from " + c.getProtectionDomain().getCodeSource().getLocation());
        }
        Class.forName("org.h2.mvstore.MVStore").getDeclaredMethod("beginUpdate", Class.forName("org.h2.mvstore.MVMap"));
        Class.forName("org.h2.mvstore.RandomAccessStore").getDeclaredMethod("isRepairNeeded");
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:h2:file:" + a[0] + "/probe", "sa", "");
             java.sql.Statement s = c.createStatement()) {
            s.execute("create table t(id int primary key)");
            s.execute("insert into t values(1)");
        }
        System.out.println("H2 " + org.h2.engine.Constants.VERSION + " is the patched copy");
    }
}
`;

/** Load H2 from a finished app with its own Java, its own class path order and, if present, its CDS archive. */
function probePackagedH2(resourcesDir, { javaHome = process.env.JAVA_HOME, log = console.log } = {}) {
    const { javaLaunchArgs } = require('../main/services/backend-service');
    const { alignLibMtimes } = require('../main/services/backend-link');
    const exe = process.platform === 'win32' ? '.exe' : '';
    const java = path.join(resourcesDir, 'jre', 'bin', 'java' + exe);
    const work = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-h2-probe-'));
    try {
        fs.writeFileSync(path.join(work, 'H2PatchProbe.java'), PROBE);
        execFileSync(path.join(javaHome, 'bin', 'javac' + exe),
            ['-nowarn', '-d', work, '-cp', path.join(resourcesDir, 'backend', 'lib', H2_JAR), path.join(work, 'H2PatchProbe.java')],
            { stdio: 'inherit' });
        alignLibMtimes(path.join(resourcesDir, 'backend', 'lib'));
        const args = javaLaunchArgs({ packaged: true, resourcesPath: resourcesDir, dataDir: work, appVersion: '0.0.0' }, java);
        const cp = args.indexOf('-cp') + 1;
        log('java ' + args.join(' '));
        args[cp] += path.delimiter + work; // behind the app's own entries, so it changes nothing before it
        const out = execFileSync(java, [...args.slice(0, -1), 'H2PatchProbe', work.split(path.sep).join('/')],
            { cwd: work, encoding: 'utf8' });
        log(out.trim());
        return out;
    } finally {
        fs.rmSync(work, { recursive: true, force: true });
    }
}

module.exports = { H2_JAR, PATCHED, patchH2Jar, probePackagedH2 };

if (require.main === module) probePackagedH2(path.resolve(process.argv[2]));
