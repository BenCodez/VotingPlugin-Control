// Run with PLAYWRIGHT_MODULE pointing to an installed Playwright package if needed.
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || 'playwright');

const root = path.resolve(__dirname, '../../main/resources/web');
const origin = 'http://control.test';
const node = {
  nodeId: 'sample-backend-' + 'a'.repeat(45),
  displayName: 'SampleBackend'.repeat(8),
  platform: 'BUKKIT',
  sessionId: 'sample-session',
  online: true,
  acceptedCapabilities: [],
  detectedPlugins: [],
  backends: []
};

async function main() {
  const browser = await chromium.launch({headless: true});
  try {
    const page = await browser.newPage({viewport: {width: 390, height: 844}, reducedMotion: 'reduce'});
    page.setDefaultTimeout(5000);
    const errors = [];
    page.on('pageerror', error => errors.push(String(error)));
    await page.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) return route.abort();
      if (url.pathname === '/api/v1/auth/setup') return route.fulfill({json: {required: false}});
      if (url.pathname === '/api/v1/auth/session') return route.fulfill({json: {csrfToken: 'fixture'}});
      if (url.pathname === '/api/v1/health') return route.fulfill({json: {status: 'ok'}});
      if (url.pathname === '/api/v1/nodes') {
        return route.fulfill({json: {items: [node], total: 1, registryRevision: 1,
          backendItemsTruncated: true, backendItemsReturned: 0}});
      }
      if (url.pathname.startsWith('/api/')) return route.fulfill({json: {items: []}});
      if (url.pathname === '/') return route.fulfill({path: path.join(root, 'index.html')});
      if (/^\/[a-z-]+\.(?:js|css)$/.test(url.pathname)) {
        return route.fulfill({path: path.join(root, url.pathname.slice(1))});
      }
      return route.fulfill({status: 404});
    });

    await page.goto(origin);
    await page.locator('#home-nodes input[type=checkbox]').check();
    await page.locator('#home-continue').click();
    await page.locator('#sidebar-toggle').click();
    await page.locator('#primary-navigation [data-tab=servers]').click();
    await page.locator('#servers-panel .node').waitFor({state: 'visible'});
    await page.waitForFunction(() => document.querySelector('#message').textContent.startsWith('Showing nodes 1–1.'));
    await page.evaluate(() => window.scrollTo(0, 0));

    const layout = await page.evaluate(() => {
      const bounds = selector => {
        const element = document.querySelector(selector);
        const {left, right, top, bottom} = element.getBoundingClientRect();
        return {left, right, top, bottom, clientWidth: element.clientWidth, scrollWidth: element.scrollWidth};
      };
      return {
        viewport: document.documentElement.clientWidth,
        pageWidth: document.documentElement.scrollWidth,
        status: bounds('#message'),
        scope: bounds('#scope-bar'),
        notice: bounds('#scope-editing-notice'),
        chips: bounds('#scope-chips'),
        card: bounds('#servers-panel .node'),
        heading: bounds('#servers-panel .node-header > div'),
        badge: bounds('#servers-panel .node-header > .pill')
      };
    });
    assert.equal(layout.viewport, 390);
    assert.ok(layout.pageWidth <= layout.viewport, `Page overflows: ${JSON.stringify(layout)}`);
    assert.ok(layout.scope.top >= layout.status.bottom, `Scope bar overlaps status: ${JSON.stringify(layout)}`);
    for (const name of ['status', 'scope', 'notice', 'chips', 'card', 'heading', 'badge']) {
      const box = layout[name];
      assert.ok(box.right > box.left && box.bottom > box.top, `${name} must be visible`);
      assert.ok(box.left >= 0 && box.right <= layout.viewport, `${name} extends outside the viewport`);
      assert.ok(box.scrollWidth <= box.clientWidth + 1, `${name} has horizontal overflow: ${JSON.stringify(box)}`);
    }
    assert.ok(layout.heading.right <= layout.badge.left, 'Node identity overlaps its connectivity badge');
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
