#!/usr/bin/env node
/**
 * High/critical npm audit allowlist gate for website/.
 *
 * Fails on ANY critical advisory and on ANY high-severity advisory whose GHSA ID
 * is not explicitly allowlisted below (tracked in website/DEPENDENCY_SECURITY.md).
 */
import {execFileSync} from 'node:child_process';
import {pathToFileURL} from 'node:url';

// Upstream-blocked advisories documented in website/DEPENDENCY_SECURITY.md:
// - GHSA-vfj7-8cjw-p6xm: braces <= 3.0.3 (no upstream patched release published).
// - GHSA-42h4-gpjh-8xhf, GHSA-67qx-9g9r-35qr: domutils <= 4.0.2 (no 2.x/3.x backport;
//   domutils 4.x removes isTag/domhandler re-exports required by css-select 4.x/5.x
//   under renderkid and cheerio).
export const ALLOWED_HIGH_ADVISORIES = new Set([
  'GHSA-vfj7-8cjw-p6xm',
  'GHSA-42h4-gpjh-8xhf',
  'GHSA-67qx-9g9r-35qr',
]);

export function evaluateAudit(report) {
  const failures = [];
  const seen = new Set();
  for (const vuln of Object.values(report?.vulnerabilities ?? {})) {
    for (const via of vuln?.via ?? []) {
      if (typeof via !== 'object' || via === null) continue;
      const severity = String(via.severity ?? '').toLowerCase();
      if (severity !== 'critical' && severity !== 'high') continue;
      const url = String(via.url ?? '');
      const ghsaMatch = url.match(/GHSA-[a-z0-9-]+/i);
      const ghsa = ghsaMatch ? ghsaMatch[0] : (via.title ?? 'unknown');
      const key = `${severity}:${ghsa}:${via.name ?? ''}`;
      if (seen.has(key)) continue;
      seen.add(key);
      if (severity === 'critical' || !ALLOWED_HIGH_ADVISORIES.has(ghsa)) {
        failures.push({
          severity,
          ghsa,
          name: via.name ?? 'unknown',
          title: via.title ?? '',
          url,
        });
      }
    }
  }
  return failures;
}

function runNpmAuditJson() {
  try {
    return execFileSync('npm', ['audit', '--json'], {encoding: 'utf8', maxBuffer: 32 * 1024 * 1024});
  } catch (error) {
    if (typeof error?.stdout === 'string' && error.stdout.trim().startsWith('{')) {
      return error.stdout;
    }
    throw error;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const report = JSON.parse(runNpmAuditJson());
  const failures = evaluateAudit(report);
  if (failures.length > 0) {
    console.error('Unallowlisted high/critical npm audit advisories:');
    for (const f of failures) {
      console.error(`  - [${f.severity.toUpperCase()}] ${f.name} (${f.ghsa}): ${f.title} ${f.url}`);
    }
    process.exit(1);
  }
  console.log('Website npm audit high/critical allowlist gate passed.');
}
