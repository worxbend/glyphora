#!/usr/bin/env node
/**
 * High/critical npm audit allowlist gate for website/.
 *
 * Fails closed on audit command errors or malformed reports, fails on ANY critical
 * advisory, and fails on ANY high-severity advisory whose (package, GHSA) pair is
 * not explicitly allowlisted with an unexpired review date (tracked in
 * website/DEPENDENCY_SECURITY.md).
 */
import {execFileSync} from 'node:child_process';
import {pathToFileURL} from 'node:url';

const ADVISORY_URL_RE = /^https:\/\/github\.com\/advisories\/(GHSA-[a-z0-9-]+)$/i;

// Upstream-blocked advisories documented in website/DEPENDENCY_SECURITY.md:
// - braces (GHSA-vfj7-8cjw-p6xm): braces <= 3.0.3 (no upstream patched release published).
// - domutils (GHSA-42h4-gpjh-8xhf, GHSA-67qx-9g9r-35qr): domutils <= 4.0.2 (no 2.x/3.x
//   backport; domutils 4.x removes isTag/domhandler re-exports required by css-select
//   4.x/5.x under renderkid and cheerio).
export const ALLOWED_HIGH_ADVISORIES = Object.freeze([
  Object.freeze({package: 'braces', ghsa: 'GHSA-vfj7-8cjw-p6xm', expiresOn: '2027-06-30'}),
  Object.freeze({package: 'domutils', ghsa: 'GHSA-42h4-gpjh-8xhf', expiresOn: '2027-06-30'}),
  Object.freeze({package: 'domutils', ghsa: 'GHSA-67qx-9g9r-35qr', expiresOn: '2027-06-30'}),
]);

function findActiveAllowlistEntry(pkg, ghsa, now) {
  const entry = ALLOWED_HIGH_ADVISORIES.find(
    (item) => item.package === pkg && item.ghsa.toLowerCase() === ghsa.toLowerCase(),
  );
  if (!entry) return {allowed: false, reason: 'unallowlisted'};
  const deadline = new Date(`${entry.expiresOn}T23:59:59Z`);
  if (Number.isNaN(deadline.getTime()) || now > deadline) {
    return {allowed: false, reason: `allowlist expired on ${entry.expiresOn}`};
  }
  return {allowed: true, reason: ''};
}

export function evaluateAudit(report, now = new Date()) {
  if (!report || typeof report !== 'object' || Array.isArray(report)) {
    throw new Error('Malformed npm audit report: expected a JSON object');
  }
  if (report.error) {
    const code = report.error.code ?? 'UNKNOWN';
    const summary = report.error.summary ?? String(report.error);
    throw new Error(`npm audit returned an error (${code}): ${summary}`);
  }
  if (report.auditReportVersion !== 2) {
    throw new Error(`Unsupported npm auditReportVersion: ${String(report.auditReportVersion)}`);
  }
  if (!report.vulnerabilities || typeof report.vulnerabilities !== 'object' || Array.isArray(report.vulnerabilities)) {
    throw new Error('Malformed npm audit report: missing vulnerabilities map');
  }
  const metaVulns = report.metadata?.vulnerabilities;
  if (!metaVulns || typeof metaVulns !== 'object') {
    throw new Error('Malformed npm audit report: missing metadata.vulnerabilities');
  }

  const failures = [];
  const seen = new Set();
  let highObjectsSeen = 0;

  for (const vuln of Object.values(report.vulnerabilities)) {
    for (const via of vuln?.via ?? []) {
      if (typeof via !== 'object' || via === null) continue;
      const severity = String(via.severity ?? '').toLowerCase();
      if (severity !== 'critical' && severity !== 'high') continue;
      if (severity === 'high') highObjectsSeen += 1;
      const url = String(via.url ?? '');
      const ghsaMatch = ADVISORY_URL_RE.exec(url);
      const ghsa = ghsaMatch ? ghsaMatch[1] : (via.title ?? 'unknown');
      const pkg = String(via.name ?? 'unknown');
      const key = `${severity}:${ghsa}:${pkg}`;
      if (seen.has(key)) continue;
      seen.add(key);

      if (severity === 'critical') {
        failures.push({severity, ghsa, name: pkg, title: via.title ?? '', url, reason: 'critical advisory'});
      } else if (!ghsaMatch) {
        failures.push({severity, ghsa, name: pkg, title: via.title ?? '', url, reason: 'non-GHSA advisory URL'});
      } else {
        const verdict = findActiveAllowlistEntry(pkg, ghsa, now);
        if (!verdict.allowed) {
          failures.push({severity, ghsa, name: pkg, title: via.title ?? '', url, reason: verdict.reason});
        }
      }
    }
  }

  if (Number(metaVulns.critical ?? 0) > 0 && !failures.some((f) => f.severity === 'critical')) {
    failures.push({
      severity: 'critical',
      ghsa: 'unknown',
      name: 'unknown',
      title: `metadata reported ${metaVulns.critical} unattributed critical vulnerabilities`,
      url: '',
      reason: 'unattributed critical count',
    });
  }
  if (Number(metaVulns.high ?? 0) > 0 && highObjectsSeen === 0) {
    failures.push({
      severity: 'high',
      ghsa: 'unknown',
      name: 'unknown',
      title: `metadata reported ${metaVulns.high} unattributed high vulnerabilities`,
      url: '',
      reason: 'unattributed high count',
    });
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
      console.error(`  - [${f.severity.toUpperCase()}] ${f.name} (${f.ghsa}, ${f.reason}): ${f.title} ${f.url}`);
    }
    process.exit(1);
  }
  console.log('Website npm audit high/critical allowlist gate passed.');
}
