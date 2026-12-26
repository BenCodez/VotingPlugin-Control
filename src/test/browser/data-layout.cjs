// Run with Node and Playwright Chromium installed. Uses the actual static page without a service.
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const web = path.resolve(__dirname, '../../main/resources/web');

test('service-site checkbox fits the Votes & Data card on mobile', async () => {
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage();
    await page.setContent(fs.readFileSync(path.join(web, 'index.html'), 'utf8').replace(/<script.*?<\/script>/gs, '').replace(/<link.*?>/g, ''));
    await page.addStyleTag({ path: path.join(web, 'app.css') });
    await page.evaluate(() => {
      document.querySelector('#app-shell').hidden = false;
      for (const panel of document.querySelectorAll('.tab-panel')) panel.hidden = panel.id !== 'data-panel';
    });
    for (const width of [320, 390, 414, 768]) {
      await page.setViewportSize({ width, height: 844 });
      const box = await page.locator('#site-resolution-disabled').boundingBox();
      assert.equal(box.width, box.height);
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
    }
  } finally {
    await browser.close();
  }
});
