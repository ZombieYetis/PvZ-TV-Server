const assert = require('node:assert/strict');
const { test, before, after } = require('node:test');
const fs = require('node:fs/promises');
const path = require('node:path');
const { chromium } = require('playwright');

const site = path.resolve(__dirname, '../../main/resources/site');
const names = [
  ['PLANT', 0, '豌豆射手', 'Peashooter', 'PLANT_0'], ['PLANT', 1, '向日葵', 'Sunflower', 'PLANT_1'],
  ['PLANT', 2, '樱桃炸弹', 'Cherry Bomb', 'PLANT_2'], ['PLANT', 3, '坚果', 'Wall-nut', 'PLANT_3'],
  ['PLANT', 4, '土豆地雷', 'Potato Mine', 'PLANT_4'], ['PLANT', 5, '寒冰射手', 'Snow Pea', 'PLANT_5'],
  ['PLANT', 9, '阳光菇', 'Sun-shroom', 'PLANT_9'], ['PLANT', 48, '冰冻生菜', 'Iceberg Lettuce', 'PLANT_48'],
  ['PLANT', 60, '巴豆', 'Chili Bean', 'PLANT_60'], ['PLANT', 61, '火龙草', 'Snapdragon'],
  ['ZOMBIE', 0, '普通僵尸', 'Zombie', 'ZOMBIE_0'], ['ZOMBIE', 1, '旗帜僵尸', 'Flag Zombie', 'ZOMBIE_1'],
  ['ZOMBIE', 2, '路障僵尸', 'Conehead Zombie', 'ZOMBIE_2'], ['ZOMBIE', 3, '撑杆僵尸', 'Pole Vaulting Zombie', 'ZOMBIE_3'],
  ['ZOMBIE', 4, '铁桶僵尸', 'Buckethead Zombie', 'ZOMBIE_4'],
  ['SPECIAL', 1, '召唤墓碑', 'Summoning Gravestone', 'MOUND_LEVEL_0'], ['SPECIAL', 0, '墓碑', 'Gravestone', 'GRAVESTONE']
].map(([card_category, card_id, zh, en, image]) => ({
  card_category, card_id, zh, en, image_url: image && '/assets/cards/SEED_PACKET_' + image + '.PNG'
}));
let browser;
before(async () => {
  browser = await chromium.launch({ headless: true, executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined });
});
after(async () => { await browser?.close(); });

async function dashboard(t, { delayDecks = false, mixedProducers = false, emptyMap = 'FOG', initialMode = null, extendedPlants = false } = {}) {
  const page = await browser.newPage({ viewport: { width: 1366, height: 900 } });
  const errors = [];
  const requestedMaps = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('request', request => {
    const url = new URL(request.url());
    if (['/api/top-decks', '/api/card-stats'].includes(url.pathname)) requestedMaps.push(url.searchParams.get('mode'));
  });
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  if (initialMode !== null) await page.addInitScript(mode => localStorage.setItem('pvz_mode', mode), initialMode);
  await page.addInitScript(() => {
    const original = CanvasRenderingContext2D.prototype.fillText;
    CanvasRenderingContext2D.prototype.fillText = function (text, ...args) {
      if (this.canvas.id === 'pie') {
        if (/^[\d,]+$/.test(String(text))) this.canvas.dataset.drawnTotal = String(text);
        else this.canvas.dataset.drawnLabel = text;
      }
      return original.call(this, text, ...args);
    };
    window.EventSource = class extends EventTarget {
      constructor(url) { super(); this.url = url; window.testEvents = this; }
    };
  });
  await page.route('http://dashboard.test/**', async route => {
    const url = new URL(route.request().url());
    let payload;
    if (url.pathname === '/api/seed-names') payload = { items: names };
    else if (url.pathname === '/api/versions') return route.fulfill({
      headers: { 'X-Dashboard-Revision': 'initial' }, json: { items: [3215, 3214] }
    });
    else if (url.pathname === '/api/top-decks') {
      if (delayDecks) await gate;
      const zombie = url.searchParams.get('side') === 'ZOMBIE';
      const night = ['NIGHT', 'FOG'].includes(url.searchParams.get('mode'));
      const keys = zombie ? ['SPECIAL:0', 'ZOMBIE:0', 'ZOMBIE:1', 'ZOMBIE:2', 'ZOMBIE:3', 'SPECIAL:1']
        : (extendedPlants ? [1, 48, 60, 61, 2, 5] : mixedProducers ? [0, 1, 9, 2, 3, 5] : [0, night ? 9 : 1, 2, 3, 4, 5])
          .map(id => 'PLANT:' + id);
      if (url.searchParams.get('extra_packet') === 'false') keys.pop();
      const plays = url.searchParams.get('netplay_version') === '3215' ? [9, 5] : [42, 72];
      payload = { total_plays: 120, items: url.searchParams.get('mode') === emptyMap ? [] : plays.map((count, index) => ({
        card_keys: (index ? keys.slice().reverse() : keys).join('|'),
        core_zh: zombie ? '路障僵尸铁桶僵尸' : '寒冰射手坚果',
        core_en: zombie ? 'Conehead Zombie + Buckethead Zombie' : 'Snow Pea + Wall-nut',
        plays: count, wins: Math.round(count * .45), win_rate: Math.round(count * .45) / count
      })) };
    } else if (url.pathname === '/api/card-stats') {
      const zombie = url.searchParams.get('side') === 'ZOMBIE';
      const [category, ids] = extendedPlants ? (zombie ? ['SPECIAL', [0]] : ['PLANT', [0, 48, 60, 61]]) : ['PLANT', [5]];
      payload = { items: ids.map(card_id => ({ card_category: category, card_id, picked: 6, banned: 11, won: 5, win_rate: 5 / 6, pick_rate: .05, ban_rate: 11 / 120 })) };
    }
    else if (url.pathname === '/api/recent-matches') payload = { items: [] };
    if (payload) return route.fulfill({ json: payload });
    const file = { '/data/': 'data.html', '/site/data.js': 'data.js', '/site/data.css': 'data.css', '/site/common.css': 'common.css' }[url.pathname];
    if (file) return route.fulfill({ body: await fs.readFile(path.join(site, file)), contentType: file.endsWith('.js') ? 'text/javascript' : file.endsWith('.css') ? 'text/css' : 'text/html' });
    if (/^\/assets\/cards\/SEED_PACKET_(?:(?:PLANT|ZOMBIE)_\d+|GRAVESTONE|MOUND_LEVEL_0)\.PNG$/.test(url.pathname)) {
      return route.fulfill({ body: await fs.readFile(path.join(site, '..', url.pathname.slice(1))), contentType: 'image/png' });
    }
    return route.fulfill({ status: 204 });
  });
  await page.goto('http://dashboard.test/data/');
  return { page, release, requestedMaps };
}

async function waitForDecks(page, total) {
  await page.waitForFunction(expected => {
    const canvas = document.querySelector('#pie');
    return !canvas.hidden && canvas.dataset.drawnTotal === String(expected);
  }, total);
  assert(await page.locator('#pie').isVisible());
  // Check actual painted sectors as well as the numeric center, without a resize or theme click.
  assert(await page.locator('#pie').evaluate(canvas => {
    const { width, height } = canvas;
    return canvas.getContext('2d').getImageData(Math.floor(width / 2), Math.floor(height * .12), 1, 1).data[3] > 0;
  }));
}

test('live updates skip applied revisions and retry failed snapshots', { timeout: 15000 }, async t => {
  const { page, requestedMaps } = await dashboard(t);
  await waitForDecks(page, 114);
  assert.equal(await page.evaluate(() => window.testEvents.url), '/api/stream?since=initial');
  await page.clock.install();
  let versions = 0;
  await page.route('**/api/versions', route => {
    versions++;
    return route.fulfill({ headers: { 'X-Dashboard-Revision': 'next' }, json: { items: [3215, 3214] } });
  });
  const notify = id => page.evaluate(lastEventId => {
    window.testEvents.dispatchEvent(new MessageEvent('settle', { lastEventId }));
  }, id);
  await page.route('**/api/top-decks?*', route => route.fulfill({ status: 503 }), { times: 1 });
  await notify('initial');
  await notify('next');
  await page.waitForSelector('.deck-empty');
  assert.equal(versions, 1);
  await page.clock.fastForward(15001);
  await waitForDecks(page, 114);
  assert.equal(versions, 2);
  await notify('next');
  await page.clock.fastForward(30001);
  await page.waitForLoadState('networkidle');
  assert.equal(versions, 2);
  assert.equal(requestedMaps.length, 6);
});

test('delayed first response paints the chart without resizing', { timeout: 15000 }, async t => {
  const { page, release } = await dashboard(t, { delayDecks: true });
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  release();
  await waitForDecks(page, 114);
  assert.equal(await page.locator('#pie').getAttribute('data-drawn-label'), 'Top 10 对局');
  assert.equal(await page.locator('.metric-row').count(), 0);
});

test('ranked decks show card art without the default producer', { timeout: 15000 }, async t => {
  const { page } = await dashboard(t);
  await page.waitForSelector('#deckList .deck-row');
  assert.deepEqual(await page.locator('.deck-row').first().locator('.deck-card').evaluateAll(images => images.map(image => image.alt)), ['豌豆射手', '樱桃炸弹', '坚果', '土豆地雷', '寒冰射手']);
  assert.equal(await page.locator('.deck-row').first().locator('.deck-cards').textContent(), '');
  await page.waitForFunction(() => [...document.querySelectorAll('.deck-row:first-child .deck-card')].every(image => image.complete && image.naturalWidth > 0));
  const before = await page.locator('#pie').evaluate(canvas => canvas.toDataURL());
  await page.locator('.deck-row').first().focus();
  assert.notEqual(await page.locator('#pie').evaluate(canvas => canvas.toDataURL()), before);
  await page.locator('#versionSel').focus();
  assert.equal(await page.locator('#pie').evaluate(canvas => canvas.toDataURL()), before);
  await page.click('#sideZombie');
  await page.waitForFunction(() => document.querySelector('.deck-card')?.alt === '普通僵尸');
  assert.equal(await page.locator('.deck-card[alt="墓碑"]').count(), 0);
  assert.equal(await page.locator('.deck-row').first().locator('.deck-card').last().getAttribute('src'), '/assets/cards/SEED_PACKET_MOUND_LEVEL_0.PNG');
  await page.waitForFunction(() => [...document.querySelectorAll('.deck-row:first-child .deck-card')].every(image => image.complete && image.naturalWidth > 0));
});

test('native card keys distinguish plants from special cards with the same ID', { timeout: 15000 }, async t => {
  const { page } = await dashboard(t, { extendedPlants: true });
  await waitForDecks(page, 114);
  const deck = page.locator('.deck-row').first();
  assert.deepEqual(await deck.locator('.deck-card-name').allTextContents(), ['火龙草']);
  assert.equal(await deck.locator('img[alt="巴豆"]').getAttribute('src'), '/assets/cards/SEED_PACKET_PLANT_60.PNG');
  await page.waitForFunction(() => document.querySelector('.deck-row img[alt="巴豆"]')?.naturalWidth > 0);
  assert.equal(await deck.locator('img[alt="冰冻生菜"]').getAttribute('src'), '/assets/cards/SEED_PACKET_PLANT_48.PNG');
  assert.deepEqual(await page.locator('#cards .seed-name').allTextContents(), ['豌豆射手', '冰冻生菜', '巴豆', '火龙草']);

  await page.click('#sideZombie');
  await page.waitForFunction(() => document.querySelector('#cards .seed-name')?.textContent === '墓碑');
  assert.equal(await deck.locator('[alt="墓碑"]').count(), 0);
  assert.equal(await page.locator('#cards .seed-thumb').getAttribute('src'), '/assets/cards/SEED_PACKET_GRAVESTONE.PNG');
});

test('filter changes, empty recovery, language and live updates redraw complete decks', { timeout: 30000 }, async t => {
  const { page } = await dashboard(t);
  await waitForDecks(page, 114);
  await page.selectOption('#versionSel', '3215');
  await waitForDecks(page, 14);
  await page.selectOption('#modeSel', 'FOG');
  await page.waitForSelector('.deck-empty');
  assert.equal(await page.locator('#pie').isVisible(), false);
  await page.selectOption('#modeSel', 'DAY');
  await waitForDecks(page, 14);
  await page.selectOption('#extraSel', 'false');
  await page.waitForFunction(() => document.querySelectorAll('.deck-row:first-child .deck-card').length === 4);
  await page.click('#sideZombie');
  await page.waitForFunction(() => document.querySelector('.deck-card')?.alt === '普通僵尸');
  await page.click('#langBtn');
  await page.waitForFunction(() => document.querySelector('.deck-card')?.alt === 'Zombie');
  assert.equal(await page.locator('#pie').getAttribute('data-drawn-label'), 'Top 10 matches');
  const lightColor = await page.locator('.deck-core-name').first().evaluate(el => getComputedStyle(el).color);
  await page.click('#themeBtn');
  assert.notEqual(await page.locator('.deck-core-name').first().evaluate(el => getComputedStyle(el).color), lightColor);
  await waitForDecks(page, 14);
  await page.selectOption('#banSel', 'false');
  await page.waitForFunction(() => document.querySelectorAll('#cards thead th').length === 5);
  assert.equal(await page.locator('#cards tbody td').count(), 5);
  await page.evaluate(() => {
    document.querySelector('#pie').dataset.drawnTotal = '';
    window.testEvents.dispatchEvent(new Event('settle'));
  });
  await waitForDecks(page, 14);
});

test('day and night maps hide only their default producer and preserve statistics', { timeout: 30000 }, async t => {
  const { page } = await dashboard(t, { mixedProducers: true, emptyMap: null });
  await waitForDecks(page, 114);
  const originalStats = await page.locator('.deck-meta').allTextContents();
  for (const [map, retainedProducer] of [['NIGHT', '向日葵'], ['POOL', '阳光菇'], ['FOG', '向日葵'], ['DAY', '阳光菇']]) {
    await page.selectOption('#modeSel', map);
    const expected = ['豌豆射手', retainedProducer, '樱桃炸弹', '坚果', '寒冰射手'];
    await page.waitForFunction(expected => JSON.stringify([...document.querySelectorAll('.deck-row:first-child .deck-card')].map(image => image.alt)) === JSON.stringify(expected), expected);
    assert.deepEqual(await page.locator('.deck-meta').allTextContents(), originalStats);
    await waitForDecks(page, 114);
  }
});

test('retired roof selection falls back to day on startup and cross-tab updates', { timeout: 15000 }, async t => {
  const { page, requestedMaps } = await dashboard(t, { initialMode: 'ROOF' });
  await waitForDecks(page, 114);
  assert.deepEqual(await page.locator('#modeSel option').evaluateAll(options => options.map(option => option.value)), ['DAY', 'NIGHT', 'POOL', 'FOG']);
  assert.equal(await page.locator('#modeSel').inputValue(), 'DAY');
  assert.equal(await page.evaluate(() => localStorage.getItem('pvz_mode')), 'DAY');
  assert(requestedMaps.length > 0 && requestedMaps.every(mode => mode === 'DAY'));
  await page.selectOption('#modeSel', 'NIGHT');
  await page.waitForFunction(() => document.querySelector('.deck-row:first-child .deck-cards').children.length === 5);
  const dayResponse = page.waitForResponse(response => {
    const url = new URL(response.url());
    return url.pathname === '/api/top-decks' && url.searchParams.get('mode') === 'DAY';
  });
  await page.evaluate(() => {
    localStorage.setItem('pvz_mode', 'ROOF');
    window.dispatchEvent(new StorageEvent('storage', { key: 'pvz_mode', newValue: 'ROOF' }));
  });
  await dayResponse;
  assert.equal(await page.locator('#modeSel').inputValue(), 'DAY');
  assert.equal(await page.evaluate(() => localStorage.getItem('pvz_mode')), 'DAY');
  await page.click('#langBtn');
  assert.deepEqual(await page.locator('#modeSel option').allTextContents(), ['Day', 'Night', 'Pool day', 'Pool fog']);
  assert(!requestedMaps.includes('ROOF'));
});

test('deck images and inline statistics fit desktop and mobile in both languages', { timeout: 30000 }, async t => {
  const { page } = await dashboard(t);
  await waitForDecks(page, 114);
  assert(await page.locator('#cards').evaluate(table => {
    const picked = table.rows[0].cells[1];
    return picked.getBoundingClientRect().left - table.getBoundingClientRect().left < table.clientWidth / 3
      && getComputedStyle(picked).textAlign === 'left';
  }));
  for (const width of [1366, 990, 768, 390, 320]) {
    await page.setViewportSize({ width, height: 900 });
    for (let language = 0; language < 2; language++) {
      await page.click('#langBtn');
      await page.waitForFunction(lang => document.documentElement.lang === lang && document.querySelector('.deck-card')?.alt === (lang === 'en' ? 'Peashooter' : '豌豆射手'), language === 0 ? 'en' : 'zh-CN');
      assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `page overflow at ${width}`);
      assert(await page.locator('.deck-cards').evaluateAll(elements => elements.every(el => el.scrollWidth <= el.clientWidth)), `deck images clipped at ${width}`);
      assert(await page.locator('.deck-heading').evaluateAll(elements => elements.every(el => {
        const name = el.querySelector('.deck-core-name').getBoundingClientRect();
        const meta = el.querySelector('.deck-meta').getBoundingClientRect();
        return Math.abs(name.top - meta.top) < 4 && meta.left >= name.right && meta.right <= el.getBoundingClientRect().right + 1;
      })), `deck statistics not inline at ${width}`);
      assert(await page.locator('.deck-core-name').evaluateAll(elements => elements.every(el => el.title.length > 0)));
    }
  }
});
