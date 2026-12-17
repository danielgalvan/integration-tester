function attachCatalog(input, kind, load, selector) {
  const connection = document.getElementById('connection');
  const box = document.createElement('div');
  box.className = 'catalog-search';
  input.before(box);
  const list = document.createElement('div');
  list.id = input.id + '-options';
  list.setAttribute('role', 'listbox');
  list.hidden = true;
  const hint = document.createElement('div');
  hint.className = 'catalog-hint';
  hint.id = input.id + '-hint';
  hint.setAttribute('role', 'status');
  box.append(input, list);
  box.closest('.row,.grid').after(hint);
  input.setAttribute('role', 'combobox');
  input.setAttribute('aria-controls', list.id);
  input.setAttribute('aria-describedby', hint.id);
  input.setAttribute('aria-autocomplete', 'list');
  let timer, request, active;
  const cache = new Map();
  function close() {
    clearTimeout(timer);
    request?.abort();
    list.hidden = true;
    list.replaceChildren();
    input.setAttribute('aria-expanded', 'false');
    input.removeAttribute('aria-activedescendant');
    active = -1;
    hint.textContent = '';
  }
  function choose(option) {
    input.value = option.textContent;
    close();
    load();
  }
  async function search(term) {
    const controller = new AbortController();
    request = controller;
    hint.textContent = 'Buscando no catálogo…';
    try {
      const key = connection.value + ':' + term.toUpperCase();
      const hit = cache.get(key);
      let data = hit?.data;
      if (!hit || Date.now() >= hit.expires) {
        const response = await fetch('/api/catalog', {
          method:'POST', signal:controller.signal,
          headers:{'X-Runner-Token':document.querySelector('meta[name="runner-token"]').content},
          body:new URLSearchParams({connection:connection.value, kind, term})
        });
        data = await response.json();
        if (controller.signal.aborted) return;
        if (!response.ok) throw new Error(data.error || data.oracleError || 'Falha na busca.');
        if (cache.size >= 40) cache.delete(cache.keys().next().value);
        cache.set(key, {data, expires:Date.now()+60000});
      }
      for (const name of data.items) {
        const option = document.createElement('div');
        option.id = list.id + '-' + list.childElementCount;
        option.setAttribute('role','option');
        option.textContent = name;
        option.onmousedown = e => e.preventDefault();
        option.onclick = () => choose(option);
        list.append(option);
      }
      list.hidden = !data.items.length;
      input.setAttribute('aria-expanded', String(!list.hidden));
      hint.textContent = list.hidden ? 'Nenhum resultado. Tente outro trecho do nome.' :
        data.more ? 'Primeiros 20 resultados. Digite mais para refinar.' : 'Use ↑ ↓ e Enter ou clique para selecionar.';
    } catch (error) {
      if (!controller.signal.aborted) hint.textContent = error.message;
    }
  }
  function schedule() {
    close();
    const term = input.value.trim();
    if (term.length < 3) hint.textContent = 'Digite ao menos 3 caracteres para buscar.';
    else {
      const hit = cache.get(connection.value + ':' + term.toUpperCase());
      if (hit && Date.now() < hit.expires) search(term);
      else timer = setTimeout(() => search(term), 250);
    }
  }
  input.addEventListener('input', schedule);
  input.addEventListener('focus', schedule);
  input.addEventListener('blur', close);
  input.addEventListener('keydown', e => {
    if (e.key === 'Escape') return close();
    if (e.key === 'Enter') {
      e.preventDefault();
      if (active >= 0) choose(list.children[active]);
      else if (input.value.trim()) { close(); load(); }
      return;
    }
    if (list.hidden || !['ArrowDown','ArrowUp'].includes(e.key)) return;
    e.preventDefault();
    const count = list.childElementCount;
    if (active >= 0) list.children[active].setAttribute('aria-selected','false');
    active = e.key === 'ArrowDown' ? (active+1)%count : (active <= 0 ? count-1 : active-1);
    const option = list.children[active];
    option.setAttribute('aria-selected','true');
    input.setAttribute('aria-activedescendant',option.id);
    option.scrollIntoView({block:'nearest'});
  });
  function reset() { close(); cache.clear(); }
  connection.addEventListener('change', reset);
  if (selector) {
    kind = selector.value;
    selector.addEventListener('change', () => { reset(); kind = selector.value; });
  }
  document.getElementById(kind === 'procedure' ? 'test-button' : 'test').addEventListener('click', reset);
  close();
}
