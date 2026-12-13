const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { test } = require('node:test');

const SCRIPTS_DIR = __dirname;
const REPO_ROOT = path.resolve(SCRIPTS_DIR, '..');
const SOURCE_SCREENSHOTS = [
  'screenshot_empty.jpg',
  'screenshot_player.jpg',
  'screenshot_export.jpg',
];

function createBannerWorkspace({ includeNodeModules = true } = {}) {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'frameecho-banner-test-'));
  const tmpScripts = path.join(tmpDir, 'scripts');
  const tmpAssets = path.join(tmpDir, 'assets');
  fs.mkdirSync(tmpScripts, { recursive: true });
  fs.mkdirSync(tmpAssets, { recursive: true });

  fs.copyFileSync(path.join(SCRIPTS_DIR, 'make_banner.js'), path.join(tmpScripts, 'make_banner.js'));
  fs.copyFileSync(path.join(REPO_ROOT, 'icon.svg'), path.join(tmpDir, 'icon.svg'));

  for (const screenshot of SOURCE_SCREENSHOTS) {
    fs.copyFileSync(path.join(REPO_ROOT, 'assets', screenshot), path.join(tmpAssets, screenshot));
  }

  if (includeNodeModules) {
    fs.symlinkSync(
      path.join(SCRIPTS_DIR, 'node_modules'),
      path.join(tmpScripts, 'node_modules'),
      'dir'
    );
  }

  return tmpDir;
}

function runMakeBanner(tmpDir) {
  return spawnSync(process.execPath, [path.join(tmpDir, 'scripts', 'make_banner.js')], {
    cwd: tmpDir,
    encoding: 'utf8',
  });
}

test('generates assets/banner.svg atomically and exits 0 with valid inputs', (t) => {
  const dir = createBannerWorkspace({ includeNodeModules: true });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const result = runMakeBanner(dir);
  assert.equal(result.status, 0, `Expected exit 0, got ${result.status}\nstderr: ${result.stderr}`);

  const bannerPath = path.join(dir, 'assets', 'banner.svg');
  assert.ok(fs.existsSync(bannerPath), 'assets/banner.svg should be created');
  const svg = fs.readFileSync(bannerPath, 'utf8');
  assert.match(svg, /<svg viewBox="0 0 1200 500"/);
  assert.match(svg, /<defs>[\s\S]*linearGradient id="glassRim"[\s\S]*<\/defs>/);
  assert.match(svg, /data:image\/jpeg;base64,/);

  const leftoverTmp = fs.readdirSync(path.join(dir, 'assets')).filter((name) => name.endsWith('.tmp'));
  assert.deepEqual(leftoverTmp, [], 'No temporary files should remain after success');
});

test('exits 1 when icon.svg is missing <defs> block and preserves existing banner.svg', (t) => {
  const dir = createBannerWorkspace({ includeNodeModules: true });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const bannerPath = path.join(dir, 'assets', 'banner.svg');
  const sentinel = '<svg id="existing-banner"/>';
  fs.writeFileSync(bannerPath, sentinel, 'utf8');
  fs.writeFileSync(path.join(dir, 'icon.svg'), '<svg viewBox="0 0 512 512"><rect width="512" height="512"/></svg>', 'utf8');

  const result = runMakeBanner(dir);
  assert.equal(result.status, 1, `Expected exit 1, got ${result.status}\nstdout: ${result.stdout}`);
  assert.match(result.stderr, /Missing <defs> block in icon\.svg/);
  assert.equal(fs.readFileSync(bannerPath, 'utf8'), sentinel, 'Existing banner.svg must remain untouched');
});

test('exits 1 when a required screenshot is missing and preserves existing banner.svg', (t) => {
  const dir = createBannerWorkspace({ includeNodeModules: true });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const bannerPath = path.join(dir, 'assets', 'banner.svg');
  const sentinel = '<svg id="existing-banner"/>';
  fs.writeFileSync(bannerPath, sentinel, 'utf8');
  fs.unlinkSync(path.join(dir, 'assets', 'screenshot_empty.jpg'));

  const result = runMakeBanner(dir);
  assert.equal(result.status, 1, `Expected exit 1, got ${result.status}\nstdout: ${result.stdout}`);
  assert.match(result.stderr, /Error creating banner:/);
  assert.equal(fs.readFileSync(bannerPath, 'utf8'), sentinel, 'Existing banner.svg must remain untouched');
});

test('exits 1 when sharp dependency is missing', (t) => {
  const dir = createBannerWorkspace({ includeNodeModules: false });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const result = runMakeBanner(dir);
  assert.equal(result.status, 1, `Expected exit 1, got ${result.status}\nstdout: ${result.stdout}`);
  assert.match(result.stderr, /Cannot find module 'sharp'/);
});
