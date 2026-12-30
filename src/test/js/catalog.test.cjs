const {test} = require('node:test');
const assert = require('node:assert/strict');
const html = require('node:fs').readFileSync('src/main/resources/web/index.html', 'utf8');
const js = html.split('<script>')[1].split('</script>')[0];
new Function(js);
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
