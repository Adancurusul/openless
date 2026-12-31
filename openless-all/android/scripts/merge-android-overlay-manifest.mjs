#!/usr/bin/env node
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const targetPath = fileURLToPath(
  new URL('../../app/src-tauri/gen/android/app/src/main/AndroidManifest.xml', import.meta.url),
);

const PERMISSIONS = [
  'android.permission.SYSTEM_ALERT_WINDOW',
  'android.permission.FOREGROUND_SERVICE',
  'android.permission.FOREGROUND_SERVICE_MICROPHONE',
  'android.permission.FOREGROUND_SERVICE_SPECIAL_USE',
  'android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS',
  'android.permission.POST_NOTIFICATIONS',
  'android.permission.ACCESS_NETWORK_STATE',
  'com.openless.dock.permission.DOCK_BRIDGE',
];

const PERMISSION_DEFINITIONS = [
  {
    name: 'com.openless.dock.permission.DOCK_BRIDGE',
    protectionLevel: 'signature',
  },
];

const QUERY_PACKAGES = [
  'com.openless.dock',
];

const APPLICATION_SNIPPET = `
        <application android:name=".OpenLessApplication">
        </application>
`;

const SERVICE_SNIPPETS = [
  `<service
            android:name=".OpenLessOverlayService"
            android:exported="false"
            android:foregroundServiceType="microphone" />`,
  `<service
            android:name=".OpenLessRuntimeService"
            android:exported="false"
            android:foregroundServiceType="specialUse">
            <property
                android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
                android:value="Keeps the IME runtime and user-initiated ChatGPT authorization callback available while the user is in another app." />
        </service>`,
  `<service
            android:name=".OpenLessImeService"
            android:exported="true"
            android:permission="android.permission.BIND_INPUT_METHOD">
            <intent-filter>
                <action android:name="android.view.InputMethod" />
            </intent-filter>
            <meta-data
                android:name="android.view.im"
                android:resource="@xml/openless_ime_method" />
        </service>`,
  `<service
            android:name=".OpenLessAccessibilityService"
            android:process=":accessibility"
            android:exported="false"
            android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
            <intent-filter>
                <action android:name="android.accessibilityservice.AccessibilityService" />
            </intent-filter>
            <meta-data
                android:name="android.accessibilityservice"
                android:resource="@xml/openless_accessibility_config" />
        </service>`,
  `<receiver
            android:name=".OpenLessVocabularyReceiver"
            android:exported="false" />`,
  `<receiver
            android:name=".OpenLessDockBridgeReceiver"
            android:exported="true"
            android:permission="com.openless.dock.permission.DOCK_BRIDGE">
            <intent-filter>
                <action android:name="com.openless.app.action.DOCK_TOGGLE_DICTATION" />
                <action android:name="com.openless.app.action.DOCK_START_DICTATION" />
                <action android:name="com.openless.app.action.DOCK_STOP_DICTATION" />
                <action android:name="com.openless.app.action.DOCK_CANCEL_DICTATION" />
                <action android:name="com.openless.app.action.DOCK_VOICE_POLISH" />
            </intent-filter>
        </receiver>`,
  `<receiver
            android:name=".OpenLessAccessibilityCommandReceiver"
            android:process=":accessibility"
            android:exported="false" />`,
  `<activity
            android:name=".OverlayPermissionActivity"
            android:exported="false"
            android:theme="@android:style/Theme.Translucent.NoTitleBar" />`,
  `<activity
            android:name=".MicrophonePermissionActivity"
            android:exported="false"
            android:theme="@android:style/Theme.Translucent.NoTitleBar" />`,
  `<activity
            android:name=".OpenLessBackendWarmupActivity"
            android:exported="false"
            android:excludeFromRecents="true"
            android:noHistory="false"
            android:launchMode="singleTask"
            android:theme="@style/Theme.openless" />`, // launcher intent-filter attached by moveLauncherIntentFilterToWarmupActivity()
  `<activity
            android:name=".OpenLessKeyboardSettingsActivity"
            android:exported="false"
            android:windowSoftInputMode="adjustResize"
            android:theme="@style/Theme.openless" />`,
  `<activity
            android:name=".OpenLessLocalMigrationActivity"
            android:exported="false"
            android:windowSoftInputMode="adjustResize"
            android:theme="@style/Theme.openless" />`,
];

function printHelp() {
  console.log(`Usage: node ../android/scripts/merge-android-overlay-manifest.mjs [options]

Merge overlay / accessibility declarations into generated AndroidManifest.xml.

Options:
  --dry-run   Print planned changes without writing
  --help      Show this help text
`);
}

function parseArgs(argv) {
  let dryRun = false;
  for (const arg of argv) {
    if (arg === '--help' || arg === '-h') {
      printHelp();
      process.exit(0);
    }
    if (arg === '--dry-run') {
      dryRun = true;
      continue;
    }
    throw new Error(`Unknown argument: ${arg}`);
  }
  return { dryRun };
}

function escapeRegex(value) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function xmlAttr(attrName, value) {
  const escapedAttr = escapeRegex(attrName);
  const escapedValue = escapeRegex(value);
  return `\\b${escapedAttr}\\s*=\\s*(?:"${escapedValue}"|'${escapedValue}')`;
}

function stripXmlComments(xml) {
  return xml.replace(/<!--[\s\S]*?-->/g, '');
}

function maskXmlComments(xml) {
  const comments = [];
  const masked = xml.replace(/<!--[\s\S]*?-->/g, (comment) => {
    const idx = comments.push(comment) - 1;
    return `\u0000OPENLESS_XML_COMMENT_${idx}\u0000`;
  });
  return {
    masked,
    restore: (text) =>
      text.replace(/\u0000OPENLESS_XML_COMMENT_(\d+)\u0000/g, (_, idx) => comments[Number(idx)]),
  };
}

function permissionExists(manifestXml, permissionName) {
  return new RegExp(`<uses-permission\\b[^>]*${xmlAttr('android:name', permissionName)}[^>]*\\/?>`).test(
    stripXmlComments(manifestXml),
  );
}

function mergePermissionDefinitions(manifestXml) {
  const { masked, restore } = maskXmlComments(manifestXml);
  let content = masked;
  let changed = false;
  for (const { name, protectionLevel } of PERMISSION_DEFINITIONS) {
    const tagRe = new RegExp(
      `<permission\\b([^>]*${xmlAttr('android:name', name)}[^>]*)\\s*(?:\\/>|>[\\s\\S]*?<\\/permission>)`,
      'g',
    );
    const canonical = `    <permission android:name="${name}" android:protectionLevel="${protectionLevel}" />`;
    const matches = [...content.matchAll(tagRe)];
    if (matches.length > 0) {
      const firstAttrs = matches[0][1];
      const alreadyCanonical =
        matches.length === 1 &&
        matches[0][0].endsWith('/>') &&
        new RegExp(xmlAttr('android:protectionLevel', protectionLevel)).test(firstAttrs);
      if (alreadyCanonical) {
        continue;
      }
      let replacedFirst = false;
      content = content.replace(tagRe, () => {
        if (!replacedFirst) {
          replacedFirst = true;
          return canonical.trim();
        }
        return '';
      });
      changed = true;
      continue;
    }
    const applicationIdx = content.indexOf('<application');
    if (applicationIdx === -1) {
      throw new Error('Target manifest is missing <application>');
    }
    content = `${content.slice(0, applicationIdx)}${canonical}\n${content.slice(applicationIdx)}`;
    changed = true;
  }
  return { content: restore(content), changed };
}

function mergePermissions(manifestXml) {
  const { masked, restore } = maskXmlComments(manifestXml);
  let content = masked;
  let changed = false;
  for (const name of PERMISSIONS) {
    if (permissionExists(content, name)) {
      continue;
    }
    const line = `    <uses-permission android:name="${name}" />`;
    const applicationIdx = content.indexOf('<application');
    if (applicationIdx === -1) {
      throw new Error('Target manifest is missing <application>');
    }
    content = `${content.slice(0, applicationIdx)}${line}\n${content.slice(applicationIdx)}`;
    changed = true;
  }
  return { content: restore(content), changed };
}

function mergeQueries(manifestXml) {
  const { masked, restore } = maskXmlComments(manifestXml);
  let content = masked;
  let changed = false;
  for (const pkg of QUERY_PACKAGES) {
    if (new RegExp(`<package\\b[^>]*${xmlAttr('android:name', pkg)}[^>]*\\/?>`).test(content)) {
      continue;
    }
    const queriesCloseIdx = content.indexOf('</queries>');
    if (queriesCloseIdx !== -1) {
      content = `${content.slice(0, queriesCloseIdx)}        <package android:name="${pkg}" />\n    ${content.slice(queriesCloseIdx)}`;
      changed = true;
      continue;
    }
    const applicationIdx = content.indexOf('<application');
    if (applicationIdx === -1) {
      throw new Error('Target manifest is missing <application>');
    }
    const block = `    <queries>\n        <package android:name="${pkg}" />\n    </queries>\n`;
    content = `${content.slice(0, applicationIdx)}${block}${content.slice(applicationIdx)}`;
    changed = true;
  }
  return { content: restore(content), changed };
}

function ensureApplicationName(manifestXml) {
  const { masked, restore } = maskXmlComments(manifestXml);
  const appTagMatch = masked.match(/<application\b[^>]*>/);
  if (!appTagMatch) {
    return { content: manifestXml, changed: false };
  }
  if (new RegExp(xmlAttr('android:name', '.OpenLessApplication')).test(appTagMatch[0])) {
    return { content: manifestXml, changed: false };
  }
  const updated = masked.replace(
    /<application(\s|>)/,
    '<application android:name=".OpenLessApplication"$1',
  );
  return { content: restore(updated), changed: updated !== masked };
}

function snippetExists(manifestXml, marker) {
  return manifestXml.includes(marker);
}

function mergeApplicationChildren(manifestXml) {
  const { masked, restore } = maskXmlComments(manifestXml);
  let content = masked;
  let changed = false;

  for (const snippet of SERVICE_SNIPPETS) {
    const marker = snippet.match(/android:name="([^"]+)"/)?.[1];
    if (!marker) {
      continue;
    }
    if (marker === '.OpenLessDockBridgeReceiver') {
      const receiverRe = new RegExp(
        `<receiver\\b([^>]*${xmlAttr('android:name', '.OpenLessDockBridgeReceiver')}[^>]*)(?:\\/>|>([\\s\\S]*?)<\\/receiver>)`,
        'g',
      );
      const hasAction = (body, action) =>
        new RegExp(`<action\\b[^>]*${xmlAttr('android:name', action)}[^>]*\\/>`).test(body);
      const isProtectedReceiver = (attrs, rawBody) => {
        const body = rawBody ?? '';
        return (
          new RegExp(xmlAttr('android:permission', 'com.openless.dock.permission.DOCK_BRIDGE')).test(attrs) &&
          new RegExp(xmlAttr('android:exported', 'true')).test(attrs) &&
          hasAction(body, 'com.openless.app.action.DOCK_TOGGLE_DICTATION') &&
          hasAction(body, 'com.openless.app.action.DOCK_START_DICTATION') &&
          hasAction(body, 'com.openless.app.action.DOCK_STOP_DICTATION') &&
          hasAction(body, 'com.openless.app.action.DOCK_CANCEL_DICTATION') &&
          hasAction(body, 'com.openless.app.action.DOCK_VOICE_POLISH')
        );
      };
      const realMatches = [...content.matchAll(receiverRe)];
      if (realMatches.length > 0) {
        const alreadySingleCanonical =
          realMatches.length === 1 && isProtectedReceiver(realMatches[0][1], realMatches[0][2]);
        if (!alreadySingleCanonical) {
          let emittedCanonical = false;
          content = content.replace(receiverRe, () => {
            if (!emittedCanonical) {
              emittedCanonical = true;
              return snippet;
            }
            return '';
          });
          changed = true;
        }
        continue;
      }
      const closingIdx = content.indexOf('</application>');
      if (closingIdx === -1) {
        throw new Error('Target manifest is missing </application>');
      }
      content = `${content.slice(0, closingIdx)}        ${snippet}\n${content.slice(closingIdx)}`;
      changed = true;
      continue;
    }
    if (marker === '.OpenLessOverlayService') {
      const serviceRe = new RegExp(
        `<service\\b([^>]*${xmlAttr('android:name', '.OpenLessOverlayService')}[^>]*)(?:\\/>|>([\\s\\S]*?)<\\/service>)`,
        'g',
      );
      const realMatches = [...content.matchAll(serviceRe)];
      if (realMatches.length > 0) {
        const attrs = realMatches[0][1];
        const alreadyCanonical =
          realMatches.length === 1 &&
          new RegExp(xmlAttr('android:exported', 'false')).test(attrs) &&
          new RegExp(xmlAttr('android:foregroundServiceType', 'microphone')).test(attrs);
        if (!alreadyCanonical) {
          let emittedCanonical = false;
          content = content.replace(serviceRe, () => {
            if (!emittedCanonical) {
              emittedCanonical = true;
              return snippet;
            }
            return '';
          });
          changed = true;
        }
        continue;
      }
    }
    if (snippetExists(content, marker)) {
      continue;
    }
    const closingIdx = content.indexOf('</application>');
    if (closingIdx === -1) {
      throw new Error('Target manifest is missing </application>');
    }
    content = `${content.slice(0, closingIdx)}        ${snippet}\n${content.slice(closingIdx)}`;
    changed = true;
  }

  return { content: restore(content), changed };
}

function updateRuntimeServicePurpose(manifestXml) {
  const content = manifestXml.replace(
    /<service\b[^>]*android:name="\.OpenLessRuntimeService"[\s\S]*?<\/service>/g,
    (block) =>
      block.replace(
        'android:value="ime_runtime"',
        'android:value="Keeps the IME runtime and user-initiated ChatGPT authorization callback available while the user is in another app."',
      ),
  );
  return { content, changed: content !== manifestXml };
}

function moveLauncherIntentFilterToWarmupActivity(manifestXml) {
  const activities = /<activity\b([^>]*?)(?:\/>|>([\s\S]*?)<\/activity>)/g;
  const filters = /<intent-filter\b[^>]*>[\s\S]*?<\/intent-filter>/g;
  const isLauncher = (filter) =>
    filter.includes('"android.intent.action.MAIN"') &&
    filter.includes('"android.intent.category.LAUNCHER"');
  const hosts = new Set([
    '.MainActivity',
    '.OpenLessBackendWarmupActivity',
    '.MicrophonePermissionActivity',
  ]);
  const nameOf = (attrs) => attrs.match(/android:name="([^"]+)"/)?.[1];
  let launcher;
  for (const [, attrs, body = ''] of manifestXml.matchAll(activities)) {
    if (hosts.has(nameOf(attrs)))
      launcher ??= [...body.matchAll(filters)].map(([filter]) => filter).find(isLauncher);
  }
  if (!launcher) return { content: manifestXml, changed: false };
  const content = manifestXml.replace(activities, (original, attrs, body = '') => {
    const name = nameOf(attrs);
    if (!hosts.has(name)) return original;
    const remaining = body.replace(filters, (filter) => (isLauncher(filter) ? '' : filter)).trim();
    if (name === '.OpenLessBackendWarmupActivity') {
      attrs = attrs.replace(/android:exported="[^"]*"/, 'android:exported="true"').trimEnd();
      return `<activity${attrs}>${remaining}${launcher}</activity>`;
    }
    if (remaining === body.trim()) return original;
    return `<activity${attrs.trimEnd()}>${remaining}</activity>`;
  });
  return { content, changed: content !== manifestXml };
}

function main() {
  const { dryRun } = parseArgs(process.argv.slice(2));

  if (!existsSync(targetPath)) {
    throw new Error(
      `Generated Android manifest not found: ${targetPath}\nRun "npm run tauri -- android init --ci" first.`,
    );
  }

  let content = readFileSync(targetPath, 'utf8');
  let changed = false;

  for (const step of [
    mergePermissionDefinitions,
    mergePermissions,
    mergeQueries,
    ensureApplicationName,
    mergeApplicationChildren,
    updateRuntimeServicePurpose,
    moveLauncherIntentFilterToWarmupActivity,
  ]) {
    const result = step(content);
    content = result.content;
    changed = changed || result.changed;
  }

  if (!changed) {
    console.log(`Overlay manifest entries already present in ${targetPath}; skipping merge.`);
    return;
  }

  if (dryRun) {
    console.log(`[dry-run] Would merge overlay manifest entries into ${targetPath}`);
    return;
  }

  writeFileSync(targetPath, content, 'utf8');
  console.log(`Merged overlay / accessibility entries into ${targetPath}`);
}

try {
  main();
} catch (error) {
  console.error(error instanceof Error ? error.message : error);
  process.exit(1);
}
