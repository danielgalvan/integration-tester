const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const test = require('node:test');

const clicks = [];
const browser = vm.createContext({
  Blob, URL, setTimeout: fn => fn(),
  document: {
    body: {append() {}},
    createElement: () => ({click() { clicks.push(this.download); }, remove() {}})
  }
});
vm.runInContext(fs.readFileSync('web/carga-csv.js', 'utf8'), browser);
const run = {
  id:'abcdef12-3456', startedAt:'2026-12-18T13:12:11-03:00', active:false,
  runAlias:'Demo', alias:'Outro', runSize:400, size:999, phase:'Concluído',
  workers:2, iterations:5, warmup:1, timeout:10, planned:10, done:10, warmed:2, seconds:0.5,
  cpfCnpj:'NAO_EXPORTAR',
  stats:['Geral','Documento','Massa'].map((scope,i) => ({
    scope, label:['Total','CPF','MULTI'][i], values:[10,20,1.5,2,2,3,4,5]
  }))
};

test('Não exporta antes ou durante a execução', () => {
  for (const data of [null, {}, {...run,active:true}]) {
    assert.equal(browser.canExportLoad(data), false);
    browser.downloadLoadCsv(data);
  }
  assert.equal(clicks.length,0);
});

test('Exporta os três recortes e a configuração original sem dados pessoais', () => {
  const csv = browser.loadCsv(run);
  assert.ok(csv.startsWith('\uFEFF'));
  const lines = csv.trimEnd().split('\r\n');
  assert.equal(lines.length,4);
  for (const line of lines) assert.equal(line.split(';').length,25);
  assert.match(lines[1], /"Demo".*;400;2;5;1;10;10;10;2;0,5;"Geral";"Total";10;20;1,5;2;2;3;4;5$/);
  assert.match(lines[2], /"Documento";"CPF"/);
  assert.match(lines[3], /"Massa";"MULTI"/);
  assert.doesNotMatch(csv,/NAO_EXPORTAR|Outro|999/);
  browser.downloadLoadCsv(run);
  assert.equal(clicks.at(-1),'carga-reserva-2026-12-18T13-12-11-abcdef12.csv');
});

test('Preserva resultados parciais e protege texto contra fórmulas', () => {
  const data = {...run,phase:'Interrompido',error:'=erro;"teste"\nlinha'};
  const csv = browser.loadCsv(data);
  assert.ok(csv.includes("\"'=erro;\"\"teste\"\"\nlinha\""));
  assert.match(csv,/"Interrompido"/);
  assert.match(csv,/"Documento"/);
  const empty = browser.loadCsv({...data,done:0,stats:null,error:'Cancelado'});
  assert.ok(empty.endsWith('"Geral";"Total";0;;;;;;;\r\n'));
});
