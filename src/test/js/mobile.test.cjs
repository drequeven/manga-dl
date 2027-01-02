const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const root = 'src/main/resources/web/';
const html = fs.readFileSync(root + 'mobile.html', 'utf8');
const script = ['preload.js','mobile.js'].map(name => fs.readFileSync(root + name,'utf8')).join('\n');
class Element {
  children = [];
  classList = {toggle() {}};
  value = '';
  hidden = false;
  append(...nodes) { this.children.push(...nodes.flatMap(node=>node.fragment ? node.children : [node])); }
  replaceChildren(...nodes) { this.children = []; this.append(...nodes); }
  scrollIntoView() {}
  get childElementCount() { return this.children.length; }
}

test('mobile search, chapter navigation, single-page progress and return to reading', async () => {
  const nodes = Object.fromEntries(Array.from(html.matchAll(/id="([^"]+)"/g), m => [m[1], new Element()]));
  const saved = new Map();
  const chapters = ['A','B'].map((id,i) => ({id, group:'book', title:'Ação', label:String(i+1), readable:true, source:'Telegram'}));
  let route;
  const context = vm.createContext({
    document:{getElementById:id=>nodes[id], createElement:()=>new Element(), createDocumentFragment:()=>Object.assign(new Element(), {fragment:true})},
    navigator:{connection:{saveData:true}}, location:new URL('https://example.test/'), window:{addEventListener:(event,fn)=>{route=fn;}},
    localStorage:{getItem:key=>saved.get(key) ?? null, setItem:(key,value)=>saved.set(key,value)},
    scrollTo(){}, Option:Element, AbortController, URLSearchParams, URL,
    fetch:async url => ({ok:true, json:async()=>url.endsWith('library') ? {chapters} : {pages:['first','second']}})
  });
  vm.runInContext(script,context);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(nodes.ahead.checked,false);
  nodes.query.value = 'acao';
  nodes.query.oninput();
  assert.equal(nodes.books.childElementCount,1);
  context.location.hash = '#obra/book';
  route();
  assert.equal(nodes.chapters.childElementCount,2);
  context.location.hash = '#ler/A';
  await route();
  assert.equal(nodes.pages.childElementCount,2);
  nodes.mode.onclick();
  nodes.forward.onclick();
  assert.equal(nodes.position.textContent,'2 / 2');
  assert.equal(saved.get('mdl.A'),'1');
  context.location.hash = '';
  route();
  assert.equal(nodes.resume.hidden,false);
  nodes.resume.onclick();
  await route();
  assert.equal(nodes.position.textContent,'2 / 2');
  nodes.forward.onclick();
  await route();
  assert.equal(nodes.chapter.value,'B');
  assert.equal(nodes.position.textContent,'1 / 2');
});
