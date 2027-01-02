const {test} = require('node:test');
const assert = require('node:assert/strict');
const html = require('node:fs').readFileSync('src/main/resources/web/index.html', 'utf8');
const js = html.split('<script>')[1].split('</script>')[0];
new Function(js);
const ChapterPreload = new Function(js.slice(js.indexOf('class ChapterPreload'),
  js.indexOf('async function requestReaderPages')) + '\nreturn ChapterPreload;')();
const chapters = Array.from({length:7}, (_, i) => ({id:i + 1}));
const pageList = async c => ({pages:[c.id + '/a', c.id + '/b']});
const imageResponse = () => new Response(new Uint8Array([1, 2, 3]));

test('four chapters ahead, first pages first, slide on navigation and release on close', async () => {
  const pages = [], images = [], progress = [];
  const cache = new ChapterPreload(async c => { pages.push(c.id); return pageList(c); },
    async (url, opts) => { assert.equal(opts.priority, 'low'); images.push(url); return imageResponse(); });
  cache.select(chapters, 0, true);
  await cache.pages(cache.current);
  await cache.prepare((...args) => progress.push(args));
  assert.deepEqual(pages, [1,2,3,4,5]);
  assert.deepEqual(images, ['2/a','3/a','4/a','5/a','2/b','3/b','4/b','5/b']);
  assert.deepEqual(progress.at(-1), [4,4,4]);
  cache.select(chapters, 1, true);
  const next = await cache.pages(cache.current);
  const img = {};
  cache.show(img, next.pages[0]);
  assert.match(img.src, /^blob:/);
  assert.equal((await fetch(img.src)).status, 200);
  await cache.prepare(() => {});
  assert.deepEqual(pages, [1,2,3,4,5,6]);
  assert.equal(images.length, 10);
  cache.select([], 0, false);
  assert.equal(cache.bytes, 0);
  assert.equal(cache.entries.size, 0);
  await assert.rejects(fetch(img.src));
});

test('opening a chapter mid-transfer reuses the image and stops the previous window', async () => {
  let finish;
  const calls = [];
  const cache = new ChapterPreload(pageList, url => {
    calls.push(url);
    return new Promise(resolve => { finish = resolve; });
  });
  cache.select(chapters, 0, true);
  const task = cache.prepare(() => {});
  await new Promise(resolve => setImmediate(resolve));
  cache.select(chapters, 1, true);
  const img = {};
  cache.show(img, '2/a');
  finish(imageResponse());
  await task;
  assert.match(img.src, /^blob:/);
  assert.deepEqual(calls, ['2/a']);
  cache.select([], 0, false);
});

test('jumping to another book aborts pending transfers and disabling stops speculation', async () => {
  let signal, finish;
  const cache = new ChapterPreload(pageList, (_, opts) => {
    signal = opts.signal;
    return new Promise(resolve => { finish = resolve; });
  });
  cache.select(chapters, 0, true);
  const task = cache.prepare(() => {});
  await new Promise(resolve => setImmediate(resolve));
  cache.select([{id:2}], 0, false);
  assert.equal(signal.aborted, true);
  finish(imageResponse());
  await task;
  assert.equal(cache.bytes, 0);
  await cache.prepare(() => assert.fail());
});

test('bounded cache, failed page lists retry on demand and uncached pages use the original URL', async () => {
  let failures = 0;
  const cache = new ChapterPreload(async c => {
    if (c.id === 2 && !failures++) throw Error('offline');
    return pageList(c);
  }, async () => imageResponse(), 4);
  cache.select(chapters, 0, true);
  await cache.prepare(() => {});
  assert.equal(cache.bytes, 3);
  cache.select(chapters, 1, true);
  assert.deepEqual((await cache.pages(cache.current)).pages, ['2/a','2/b']);
  const img = {};
  cache.show(img, '2/a');
  assert.equal(img.src, '2/a');
  cache.select([], 0, false);
});
const group = new Function(js.slice(js.indexOf('function mangaKey'), js.indexOf('let catalogRows')) +
  '\nreturn groupEditions;')();
const a = {title:'Ação!', source:'A', id:'1', authors:'João', altTitles:['Another Name']};
const b = {title:'Another Name', source:'B', id:'1', authors:'Joao'};
test('aliases, accents, duplicates and source selection', () => {
  assert.deepEqual(group([a,b,a], true), [[a,b]]);
  assert.equal(group([a,{...b,title:'Acao'}], true).length, 1);
  assert.equal(group([a,b], false).length, 2);
});
test('homonyms and independent IDs in one source', () => {
  assert.equal(group([a,{...a,id:'2'}], true).length, 2);
  assert.equal(group([a,{...b,authors:'Ana'}], true).length, 2);
  assert.equal(group([a,{...b,title:'Another Name 2'}], true).length, 2);
});

test('novels follow the book source even when opened from the library', () => {
  const api = new Function(js.slice(js.indexOf('function novelApi'), js.indexOf('function webnovelLink')) +
    '\nreturn novelApi;')();
  assert.equal(api({source:'WEBNOVEL', format:'EPUB'}), '/api/novels/webnovel');
  assert.equal(api({source:'WNTL'}), '/api/novels/wntl');
  assert.equal(api({format:'EPUB'}), '/api/novels/wntl');
});

test('all novel options route to their own API, keeping PT and EN editions distinct', () => {
  const options = html.match(/<select id="novelSource"[\s\S]+?<\/select>/)[0];
  const values = Array.from(options.matchAll(/<option value="([^"]+)"/g), m => m[1]);
  const api = new Function(js.slice(js.indexOf('function novelApi'), js.indexOf('function webnovelLink')) +
    '\nreturn novelApi;')();
  for (const key of ['novera-pt','matcha-pt','novelmania-pt','ranobeki-pt','webnovel-pt',
      'freewebnovel-en','novelfull-en','ranobeki-en','webnovel-en','wntl']) {
    assert.ok(values.includes(key), key);
    const source = key.split('-')[0];
    assert.equal(api({source:source.toUpperCase()}), '/api/novels/' + source);
  }
  assert.throws(() => api({source:'../outside'}));
});

test('mixing pages keeps selection identities and sorts the chapters for EPUB', () => {
  const merge = new Function(js.slice(js.indexOf('function mergeChapterPage'), js.indexOf('function updateChapterPages')) +
    '\nreturn mergeChapterPage;')();
  const first = merge([], [{index:0, file:'a'}], 1);
  const third = merge(first, [{index:200, file:'c'}], 3);
  const all = merge(third, [{index:100, file:'b'}, {index:101, file:'c'}], 2);
  assert.deepEqual(all.map(x => x.file), ['a','b','c']);
  assert.deepEqual(all.map(x => x.indexPage), [1,2,3]);
  assert.equal(all[2], third[1]);
  assert.equal(all[0], first[0]);
});

test('gap summary lists sources and compact ranges', () => {
  const summary = new Function(js.slice(js.indexOf('function numberRanges'), js.indexOf('async function fillNovelGaps')) +
    '\nreturn fillSummary;')();
  assert.equal(summary({gaps:5, filled:1, extra:[10,11], used:[{label:'B', count:1}], missing:[5,6,7,9], notes:['C indisponível agora.']}),
    'Completei 1 de 5 capítulos que faltavam. Continuei depois do fim desta fonte: 10–11. Origem: 1 de B. Ainda faltam: 5–7, 9. C indisponível agora.');
  assert.equal(summary({gaps:0, filled:0, extra:[], used:[], missing:[], notes:[]}), 'Nenhum número faltando no meio desta fonte.');
});
