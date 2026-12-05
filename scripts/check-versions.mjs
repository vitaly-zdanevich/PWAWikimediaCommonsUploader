// Verifies that app versions stay in sync across JS, Rust, Android, and Fastlane metadata.
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

const root = new URL('../', import.meta.url).pathname;
const read = (rel) => readFileSync(join(root, rel), 'utf8');

const pkg = JSON.parse(read('package.json'));
const ver = pkg.version;
const m = /^(\d+)\.(\d+)\.(\d+)$/.exec(ver);
if (!m) {
	console.error(`Invalid semver in package.json: ${ver}`);
	process.exit(1);
}
const expectedCode = Number(m[1]) * 10000 + Number(m[2]) * 100 + Number(m[3]);

const errors = [];

const lock = JSON.parse(read('package-lock.json'));
if (lock.version !== ver || lock.packages?.['']?.version !== ver) {
	errors.push(`package-lock.json version (${lock.version}) != package.json (${ver})`);
}

const cargoToml = read('Cargo.toml');
const cargoVer = /^version\s*=\s*"([^"]+)"/m.exec(cargoToml)?.[1];
if (cargoVer !== ver) {
	errors.push(`Cargo.toml version (${cargoVer}) != package.json (${ver})`);
}

const cargoLock = read('Cargo.lock');
const cargoLockVer = /name\s*=\s*"commons-format-converter"\r?\nversion\s*=\s*"([^"]+)"/.exec(cargoLock)?.[1];
if (cargoLockVer !== ver) {
	errors.push(`Cargo.lock version (${cargoLockVer}) != package.json (${ver})`);
}

const gradle = read('android/app/build.gradle.kts');
const gradleVer = /\bversionName\s*=\s*"([^"]+)"/.exec(gradle)?.[1];
const gradleCode = Number(/\bversionCode\s*=\s*(\d+)/.exec(gradle)?.[1]);
if (gradleVer !== ver) {
	errors.push(`android/app/build.gradle.kts versionName (${gradleVer}) != package.json (${ver})`);
}
if (gradleCode !== expectedCode) {
	errors.push(
		`android/app/build.gradle.kts versionCode (${gradleCode}) != expected ${expectedCode} for ${ver}`,
	);
}

const shortDescPath = 'fastlane/metadata/android/en-US/short_description.txt';
if (existsSync(join(root, shortDescPath))) {
	const shortDesc = read(shortDescPath).trim();
	if (shortDesc.length === 0 || shortDesc.length > 80) {
		errors.push(`${shortDescPath} length (${shortDesc.length}) must be 1..80 characters`);
	}
}

if (errors.length) {
	for (const e of errors) console.error('version check failed:', e);
	process.exit(1);
}

console.log(`versions OK: v${ver} (Android versionCode ${expectedCode})`);
