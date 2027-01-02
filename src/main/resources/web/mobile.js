'use strict';
const el = id => document.getElementById(id);
const groups = new Map(), byId = new Map();
const norm = text => text.normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase();
const saved = key => { try { return localStorage.getItem('mdl.' + key); } catch { return null; } };
function save(key, value) { try { localStorage.setItem('mdl.' + key, value); } catch {} }
let rows = [], index = 0, pages = [], page = 0, request = 0, single = saved('mode') === 'single';
el('ahead').checked = saved('ahead') === 'on' || (!saved('ahead') && !navigator.connection?.saveData);
const cache = new ChapterPreload(async (row, i, signal, background, following) => {
  const params = new URLSearchParams({id:row.id});
  if (following.length) params.set('ahead', following.join(','));
  const res = await fetch('/api/telegram/pages?' + params, {signal, priority:background ? 'low' : 'high'});
  if (!res.ok) throw Error('Não foi possível abrir o capítulo. Tente novamente.');
  return res.json();
}, (src, options) => fetch(src, options), 48 * 1024 * 1024);

function text(tag, value) {
  const node = document.createElement(tag);
  node.textContent = value;
  return node;
}
function rowButton(title, detail, action) {
  const button = document.createElement('button');
  button.className = 'row';
  const labels = document.createElement('span');
  labels.append(text('strong',title), text('small',detail));
  const arrow = text('span','›');
  arrow.className = 'arrow';
  button.append(labels, arrow);
  button.onclick = action;
  return button;
}
function read(id) { location.hash = 'ler/' + id; }
function book(group) { location.hash = 'obra/' + group; }
function library() {
  const recent = byId.get(saved('last'));
  el('resume').hidden = !recent;
  if (recent) {
    el('resume').replaceChildren(text('small','Continuar lendo'), text('strong',recent.title),
      text('span','Cap. ' + recent.label + ' · Página ' + (Number(saved(recent.id)) + 1) + ' ›'));
    el('resume').onclick = () => read(recent.id);
  }
  const query = norm(el('query').value.trim());
  const list = document.createDocumentFragment();
  for (const [key, chapters] of groups) {
    const first = chapters[0];
    if (!norm(first.title + ' ' + first.source).includes(query)) continue;
    const detail = [first.source, chapters.length + ' cap.'].filter(Boolean).join(' · ');
    list.append(rowButton(first.title, detail, () => book(key)));
  }
  el('status').textContent = list.childElementCount ? list.childElementCount + ' tópicos' : 'Nenhuma obra encontrada.';
  el('books').replaceChildren(list);
}
function showBook() {
  el('title').textContent = rows[0].title;
  el('count').textContent = rows.length + ' capítulos';
  const chapters = el('order').value === 'asc' ? [...rows] : [...rows].reverse();
  el('chapters').replaceChildren(...chapters.map(row => {
    const pos = saved(row.id);
    const detail = !row.readable ? 'Indisponível' : pos === null ? 'Ler' : 'Retomar na página ' + (Number(pos) + 1);
    const button = rowButton('Capítulo ' + row.label, detail, () => read(row.id));
    button.disabled = !row.readable;
    return button;
  }));
}
function record() {
  if (!pages.length || el('reader').hidden) return;
  save('last', rows[index].id);
  save(rows[index].id, String(page));
  el('position').textContent = (page+1) + ' / ' + pages.length;
  el('previous').disabled = index === 0 && (!single || page === 0);
  el('forward').disabled = index === rows.length-1 && (!single || page === pages.length-1);
}
function prepare() {
  cache.prepare((ready, full, total) => {
    el('progress').textContent = ready < total ? 'Início pronto: ' + ready + '/' + total : 'Capítulos completos: ' + full + '/' + total;
  });
}
function display() {
  const body = el('pages');
  el('mode').textContent = single ? 'Rolagem' : 'Página';
  body.classList.toggle('single', single);
  body.replaceChildren();
  body.scrollTop = 0;
  if (!pages.length) return;
  const start = page;
  const image = i => {
    const img = document.createElement('img');
    img.alt = 'Página ' + (i+1);
    img.loading = Math.abs(i-start) <= 1 ? 'eager' : 'lazy';
    if (i === start) img.fetchPriority = 'high';
    img.onload = () => {
      if (!img.isConnected) return;
      img.className = 'loaded';
      if (i === start) prepare();
    };
    img.onerror = () => {
      if (!img.isConnected) return;
      if (img.src.startsWith('blob:')) { img.src = pages[i]; return; }
      img.alt = 'Toque para tentar carregar a página ' + (i+1);
      img.onclick = () => { img.src = pages[i]; };
    };
    if (single) img.onclick = ev => move(ev.clientX < innerWidth/2 ? -1 : 1);
    cache.show(img, pages[i]);
    return img;
  };
  if (single) body.append(image(page));
  else {
    const fragment = document.createDocumentFragment();
    pages.forEach((_,i) => fragment.append(image(i)));
    body.append(fragment);
    body.children[page].scrollIntoView({block:'start'});
  }
  record();
}
let scrolling = false;
el('pages').onscroll = () => {
  if (scrolling || single || !pages.length) return;
  scrolling = true;
  requestAnimationFrame(() => {
    scrolling = false;
    const body = el('pages');
    if (!pages.length || single || !body.children.length) return;
    const rect = body.getBoundingClientRect();
    const target = rect.top + rect.height * .35;
    let i = page;
    while (i > 0 && body.children[i].getBoundingClientRect().top > target) i--;
    while (i+1 < pages.length && body.children[i].getBoundingClientRect().bottom <= target) i++;
    if (i !== page) { page = i; record(); }
  });
};
function move(delta) {
  const next = page + delta;
  if (single && next >= 0 && next < pages.length) {
    page = next;
    display();
  } else if (rows[index+delta]) read(rows[index+delta].id);
}
async function openChapter(row) {
  const current = ++request;
  rows = groups.get(row.group);
  index = rows.indexOf(row);
  pages = [];
  el('home').hidden = true;
  el('reader').hidden = false;
  el('pages').replaceChildren(text('p','Carregando páginas…'));
  el('chapter').replaceChildren(...rows.map(c => new Option('Cap. ' + c.label, c.id)));
  el('chapter').value = row.id;
  el('position').textContent = '…';
  el('progress').textContent = '';
  el('previous').disabled = index === 0;
  el('forward').disabled = index === rows.length - 1;
  cache.select(rows, index, el('ahead').checked);
  try {
    const data = await cache.pages(cache.current);
    if (current !== request) return;
    pages = data.pages;
    if (!pages.length) throw Error('Capítulo sem páginas.');
    page = Math.min(pages.length-1, Math.max(0, Number(saved(row.id)) || 0));
    display();
  } catch (error) {
    if (current !== request) return;
    const retry = text('button','Tentar novamente');
    retry.onclick = () => openChapter(row);
    el('pages').replaceChildren(text('p', error.message), retry);
  }
}
function route() {
  const [type,key] = location.hash.slice(1).split('/');
  if (type === 'ler' && byId.has(key)) return openChapter(byId.get(key));
  request++;
  cache.select([],0,false);
  pages = [];
  el('pages').replaceChildren();
  el('reader').hidden = true;
  el('home').hidden = false;
  const detail = type === 'obra' && groups.has(key);
  el('library').hidden = detail;
  el('book').hidden = !detail;
  if (detail) { rows = groups.get(key); showBook(); }
  else library();
  scrollTo(0,0);
}
el('order').onchange = showBook;
el('query').oninput = library;
el('reload').onclick = () => location.reload();
el('back').onclick = () => { location.hash = ''; };
el('close').onclick = () => book(rows[index].group);
el('chapter').onchange = ev => read(ev.target.value);
el('previous').onclick = () => move(-1);
el('forward').onclick = () => move(1);
el('mode').onclick = () => {
  single = !single;
  save('mode', single ? 'single' : 'scroll');
  if (pages.length) display();
};
el('ahead').onchange = () => {
  save('ahead', el('ahead').checked ? 'on' : 'off');
  cache.select(rows,index,el('ahead').checked);
  el('progress').textContent = '';
  if (pages.length) prepare();
};
window.addEventListener('hashchange',route);
async function load() {
  try {
    const res = await fetch('/api/telegram/library');
    if (!res.ok) throw Error();
    const data = await res.json();
    for (const row of data.chapters) {
      if (!groups.has(row.group)) groups.set(row.group, []);
      groups.get(row.group).push(row);
      byId.set(row.id,row);
    }
    route();
  } catch {
    el('status').textContent = 'Biblioteca indisponível. Confira a conexão e toque em Atualizar.';
  }
}
load();
