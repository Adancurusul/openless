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
} finally {
  rmSync(sandbox, { recursive: true, force: true });
}
console.log('overlay manifest merge tests passed');
