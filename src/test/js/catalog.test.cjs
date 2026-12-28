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
