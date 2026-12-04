// Capture a real browser viewport over the saved client stdout. Only scroll and zoom the log.
const { chromium } = require('playwright');
const { pathToFileURL } = require('node:url');
const path = require('node:path');

async function main() {
  const [input, output] = process.argv.slice(2);
  if (!input || !output) throw new Error('Usage: node capture_a3_log.cjs client.log capture.png');
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
  try {
    const page = await browser.newPage({ viewport: { width: 810, height: 452 }, deviceScaleFactor: 2 });
    await page.goto(pathToFileURL(path.resolve(input)).href);
    await page.locator('pre').evaluate(pre => {
      pre.style.fontSize = '17px';
      pre.style.lineHeight = '23px';
      const text = pre.firstChild;
      const pos = text.textContent.lastIndexOf('  "activeSkiers": [');
      if (pos < 0) throw new Error('No window-count results in client output');
      const range = document.createRange();
      range.setStart(text, pos);
      range.setEnd(text, pos + 1);
      window.scrollBy(0, range.getBoundingClientRect().top - 12);
    });
    await page.screenshot({ path: output });
  } finally {
    await browser.close();
  }
}
main().catch(e => { console.error(e); process.exitCode = 1; });
