import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, copyFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
const sandbox = mkdtempSync(join(tmpdir(), 'openless-overlay-manifest-'));
const root = join(sandbox, 'app');
mkdirSync(root, { recursive: true });
try {
  mkdirSync(join(root, '../android/scripts'), { recursive: true });
  const script = join(root, '../android/scripts/merge-android-overlay-manifest.mjs');
  copyFileSync(
    new URL('../../android/scripts/merge-android-overlay-manifest.mjs', import.meta.url),
    script,
  );
  const directory = join(root, 'src-tauri/gen/android/app/src/main');
  mkdirSync(directory, { recursive: true });
  const manifest = join(directory, 'AndroidManifest.xml');
  const filter =
    '<intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>';
  const other = '<intent-filter><action android:name="example.OTHER"/></intent-filter>';
  for (const source of ['.MainActivity', '.MicrophonePermissionActivity']) {
    writeFileSync(
      manifest,
      `<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><activity android:name=".MainActivity" android:exported="true">${source === '.MainActivity' ? filter : ''}${other}</activity>${source === '.MicrophonePermissionActivity' ? `<activity android:name="${source}" android:exported="true">${filter}</activity>` : ''}</application></manifest>`,
    );
    const run = () => {
      const result = spawnSync(process.execPath, [script], { encoding: 'utf8' });
      assert.equal(result.status, 0, result.stderr);
      return readFileSync(manifest, 'utf8');
    };
    const first = run();
    assert.equal(run(), first, 'repeated merge must preserve the complete document');
    assert.equal(run(), first);
    assert.ok(first.includes(other), 'unrelated filter must survive');
    assert.ok(
      first.includes(
        '<permission android:name="com.openless.dock.permission.DOCK_BRIDGE" android:protectionLevel="signature" />',
      ),
      'dock bridge signature permission definition must be merged',
    );
    assert.ok(
      first.includes('android:name="com.openless.dock.permission.DOCK_BRIDGE"'),
      'dock bridge permission must be merged',
    );
    assert.ok(
      first.includes('android:name="com.openless.dock"'),
      'dock package visibility query must be merged',
    );
    assert.ok(
      first.includes('android:name=".OpenLessDockBridgeReceiver"'),
      'dock bridge receiver must be merged',
    );
    const parsed = spawnSync(
      process.platform === 'win32' ? 'python' : 'python3',
      [
        '-c',
        `import sys,json,xml.etree.ElementTree as E
ns='{http://schemas.android.com/apk/res/android}'
root=E.fromstring(sys.stdin.read())
print(json.dumps([a.get(ns+'name') for a in root.findall('./application/activity') if any(c.get(ns+'name')=='android.intent.category.LAUNCHER' for c in a.findall('./intent-filter/category'))]))`,
      ],
      { input: first, encoding: 'utf8' },
    );
    assert.equal(parsed.status, 0, parsed.stderr);
    assert.deepEqual(JSON.parse(parsed.stdout), ['.OpenLessBackendWarmupActivity']);
  }

  // Pre-existing unprotected receiver (including comment-spoofed permission) and non-self-closing
  // non-signature permission must be upgraded cleanly.
  writeFileSync(
    manifest,
    `<manifest xmlns:android="http://schemas.android.com/apk/res/android"><permission android:name="com.openless.dock.permission.DOCK_BRIDGE" android:protectionLevel="normal"></permission><application><receiver android:name=".OpenLessDockBridgeReceiver" android:exported="true"><!-- android:permission="com.openless.dock.permission.DOCK_BRIDGE" com.openless.app.action.DOCK_TOGGLE_DICTATION com.openless.app.action.DOCK_START_DICTATION com.openless.app.action.DOCK_STOP_DICTATION com.openless.app.action.DOCK_CANCEL_DICTATION com.openless.app.action.DOCK_VOICE_POLISH --></receiver><activity android:name=".MainActivity" android:exported="true">${filter}</activity></application></manifest>`,
  );
  const upgradedRes = spawnSync(process.execPath, [script], { encoding: 'utf8' });
  assert.equal(upgradedRes.status, 0, upgradedRes.stderr);
  const upgraded = readFileSync(manifest, 'utf8');
  assert.ok(
    upgraded.includes(
      '<permission android:name="com.openless.dock.permission.DOCK_BRIDGE" android:protectionLevel="signature" />',
    ),
    'non-signature non-self-closing DOCK_BRIDGE permission must be upgraded to signature',
  );
  assert.ok(
    !upgraded.includes('android:protectionLevel="normal"'),
    'downgraded permission must not survive merge',
  );
  const receiverOpenTag = upgraded.match(/<receiver\b[^>]*android:name="\.OpenLessDockBridgeReceiver"[^>]*>/)?.[0] ?? '';
  assert.ok(
    receiverOpenTag.includes('android:permission="com.openless.dock.permission.DOCK_BRIDGE"'),
    'comment-spoofed OpenLessDockBridgeReceiver must be replaced with real permission attribute on opening tag',
  );
  assert.ok(
    upgraded.includes('<action android:name="com.openless.app.action.DOCK_CANCEL_DICTATION" />'),
    'upgraded OpenLessDockBridgeReceiver must include real intent-filter action elements',
  );

  // Commented permission/uses-permission/queries/receiver must NEVER shadow real elements or leave
  // a real unprotected duplicate receiver un-upgraded.
  writeFileSync(
    manifest,
    `<manifest xmlns:android="http://schemas.android.com/apk/res/android">
      <!-- <permission android:name="com.openless.dock.permission.DOCK_BRIDGE" android:protectionLevel="signature" /> -->
      <!-- <uses-permission android:name="com.openless.dock.permission.DOCK_BRIDGE" /> -->
      <!-- <queries><package android:name="com.openless.dock" /></queries> -->
      <application>
        <!-- <receiver android:name=".OpenLessDockBridgeReceiver" android:exported="true" /> -->
        <service android:name=".OpenLessOverlayService" android:exported="true" />
        <receiver android:name=".OpenLessDockBridgeReceiver" android:exported="true" />
        <receiver android:name=".OpenLessDockBridgeReceiver" android:exported="true" />
        <activity android:name=".MainActivity" android:exported="true">${filter}</activity>
      </application>
    </manifest>`,
  );
  const commentedRes = spawnSync(process.execPath, [script], { encoding: 'utf8' });
  assert.equal(commentedRes.status, 0, commentedRes.stderr);
  const commentedOut = readFileSync(manifest, 'utf8');
  const uncommented = commentedOut.replace(/<!--[\s\S]*?-->/g, '');
  const liveOverlayServices = uncommented.match(/<service\b[^>]*android:name="\.OpenLessOverlayService"[^>]*>/g) ?? [];
  assert.equal(liveOverlayServices.length, 1, 'OpenLessOverlayService must be single canonical entry');
  assert.ok(
    liveOverlayServices[0].includes('android:exported="false"') &&
      liveOverlayServices[0].includes('android:foregroundServiceType="microphone"'),
    'insecure exported OpenLessOverlayService must be canonicalized to exported=false microphone FGS',
  );
  const livePerms = uncommented.match(/<permission\b[^>]*android:name="com\.openless\.dock\.permission\.DOCK_BRIDGE"[^>]*>/g) ?? [];
  assert.equal(livePerms.length, 1, 'real signature permission must be inserted outside comments');
  assert.ok(livePerms[0].includes('android:protectionLevel="signature"'));
  assert.ok(
    /<uses-permission\b[^>]*android:name="com\.openless\.dock\.permission\.DOCK_BRIDGE"/.test(uncommented),
    'real uses-permission must be inserted outside comments',
  );
  assert.ok(
    /<package\b[^>]*android:name="com\.openless\.dock"/.test(uncommented),
    'real dock query package must be inserted outside comments',
  );
  const liveReceivers = uncommented.match(/<receiver\b[^>]*android:name="\.OpenLessDockBridgeReceiver"[^>]*>/g) ?? [];
  assert.equal(liveReceivers.length, 1, 'duplicate real receivers must collapse to one canonical receiver');
  assert.ok(
    liveReceivers[0].includes('android:permission="com.openless.dock.permission.DOCK_BRIDGE"'),
    'real receiver after commented receiver must be upgraded with DOCK_BRIDGE permission',
  );

  // Valid single-quoted/spaced XML attributes and commented <application android:name=".OpenLessApplication">
  // must be detected, canonicalized without duplication, and never fool ensureApplicationName.
  writeFileSync(
    manifest,
    `<manifest xmlns:android="http://schemas.android.com/apk/res/android">
      <permission android:name = 'com.openless.dock.permission.DOCK_BRIDGE' android:protectionLevel = 'normal' />
      <!-- <application android:name=".OpenLessApplication"> -->
      <application>
        <meta-data android:name=".OpenLessApplication" android:value="decoy" />
        <service android:name = '.OpenLessOverlayService' android:exported = 'true' />
        <receiver android:name = '.OpenLessDockBridgeReceiver' android:exported = 'true' />
        <activity android:name=".MainActivity" android:exported="true">${filter}</activity>
      </application>
    </manifest>`,
  );
  const variantRes = spawnSync(process.execPath, [script], { encoding: 'utf8' });
  assert.equal(variantRes.status, 0, variantRes.stderr);
  const variantUncommented = readFileSync(manifest, 'utf8').replace(/<!--[\s\S]*?-->/g, '');
  assert.ok(
    /<application\b[^>]*android:name="\.OpenLessApplication"/.test(variantUncommented),
    'real <application> must receive android:name=".OpenLessApplication" even after commented declaration',
  );
  const variantReceivers = variantUncommented.match(/<receiver\b[^>]*OpenLessDockBridgeReceiver[^>]*>/g) ?? [];
  assert.equal(variantReceivers.length, 1, 'single-quoted/spaced receiver must be replaced, not duplicated');
  assert.ok(
    variantReceivers[0].includes('android:permission="com.openless.dock.permission.DOCK_BRIDGE"'),
    'single-quoted/spaced receiver must be upgraded with DOCK_BRIDGE permission',
  );
  const variantPerms = variantUncommented.match(/<permission\b[^>]*DOCK_BRIDGE[^>]*>/g) ?? [];
  assert.equal(variantPerms.length, 1, 'single-quoted/spaced permission must be upgraded in place');
  assert.ok(variantPerms[0].includes('android:protectionLevel="signature"'));
  const variantServices = variantUncommented.match(/<service\b[^>]*OpenLessOverlayService[^>]*>/g) ?? [];
  assert.equal(variantServices.length, 1, 'single-quoted/spaced overlay service must be canonicalized in place');
  assert.ok(variantServices[0].includes('android:exported="false"'));
} finally {
  rmSync(sandbox, { recursive: true, force: true });
}
console.log('overlay manifest merge tests passed');
