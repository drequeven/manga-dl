// Cache compressed images, not decoded bitmaps. Keep the current chapter and four successors.
class ChapterPreload {
  constructor(loadPages, fetchImage, limit = 96 * 1024 * 1024) {
    this.loadPages = loadPages;
    this.fetchImage = fetchImage;
    this.limit = limit;
    this.bytes = 0;
    this.entries = new Map();
    this.generation = 0;
  }

  select(chapters, index, enabled) {
    this.generation++;
    this.started = false;
    this.next = [];
    const keep = new Set();
    for (let i = index; i < Math.min(chapters.length, index + (enabled ? 5 : 1)); i++) {
      const chapter = chapters[i];
      if (i !== index && chapter.readable === false) continue;
      keep.add(chapter);
      if (!this.entries.has(chapter)) {
        this.entries.set(chapter, {chapter, index:i, controller:new AbortController(), images:new Map()});
      }
      if (i !== index) this.next.push(this.entries.get(chapter));
    }
    for (const [chapter, entry] of this.entries) {
      if (keep.has(chapter)) continue;
      entry.controller.abort();
      for (const {url, size} of entry.images.values()) {
        URL.revokeObjectURL(url);
        this.bytes -= size;
      }
      this.entries.delete(chapter);
    }
    this.current = this.entries.get(chapters[index]);
  }

  pages(entry) {
    if (!entry.request) {
      const following = entry === this.current ? this.next.map(item => item.chapter.id) : [];
      entry.request = this.loadPages(entry.chapter, entry.index, entry.controller.signal, entry !== this.current, following)
        .then(data => {
          entry.data = data;
          return data;
        }).catch(err => {
          entry.request = null;
          throw err;
        });
    }
    return entry.request;
  }

  async store(entry, src) {
    const signal = entry.controller.signal;
    const res = await this.fetchImage(src, {signal, priority:'low'});
    if (!res.ok || signal.aborted) return;
    const blob = await res.blob();
    if (signal.aborted || !blob.size || this.bytes + blob.size > this.limit ||
        entry.images.has(src)) return;
    entry.images.set(src, {url:URL.createObjectURL(blob), size:blob.size});
    this.bytes += blob.size;
  }

  async prepare(report) {
    if (this.started || !this.next.length) return;
    this.started = true;
    const generation = this.generation;
    const next = this.next;
    const active = () => generation === this.generation;
    const update = () => {
      if (!active()) return;
      const opened = next.filter(e => e.images.has(e.data?.pages?.[0])).length;
      const full = next.filter(e => e.data?.pages?.length && e.images.size === e.data.pages.length).length;
      report(opened, full, next.length);
    };
    update();
    // First make quick jumps possible, then fill complete chapters nearest first.
    for (const first of [true, false]) {
      for (const entry of next) {
        if (!active() || this.bytes >= this.limit) return;
        try {
          if (!first && !entry.data) continue;
          const data = await this.pages(entry);
          if (!active()) return;
          const pages = data.pages || [];
          for (const src of first ? pages.slice(0, 1) : pages.slice(1)) {
            if (!active() || this.bytes >= this.limit) return;
            if (entry.images.has(src)) continue;
            if (entry.pending && entry.pendingSrc !== src) {
              await entry.pending;
              if (!active()) return;
            }
            if (!entry.pending) {
              entry.pendingSrc = src;
              entry.pending = this.store(entry, src).finally(() => { entry.pending = null; });
            }
            await entry.pending;
            if (!entry.images.has(src)) break;
            update();
          }
        } catch (_) {
          // A failed speculative request must not prevent normal foreground loading.
        }
      }
    }
    update();
  }

  show(img, src) {
    const entry = this.current;
    const apply = () => {
      if (entry === this.current) img.src = entry.images.get(src)?.url || src;
    };
    if (entry.pending && entry.pendingSrc === src) entry.pending.then(apply, apply);
    else apply();
  }
}
