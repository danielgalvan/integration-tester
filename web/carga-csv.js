'use strict';

function canExportLoad(run) {
  return Boolean(run?.id && !run.active && (run.stats?.length || run.error));
}

function loadCsvCell(value) {
  if (value == null) return '';
  if (typeof value === 'number') {
    return Number.isFinite(value) ? String(value).replace('.', ',') : '';
  }
  let text = String(value);
  // Evita que planilhas executem texto como fórmula.
  if (/^\s*[=+\-@]/.test(text)) text = "'" + text;
  return '"' + text.replaceAll('"', '""') + '"';
}

function loadCsv(run) {
  if (!canExportLoad(run)) throw new Error('Sem resultado disponível.');
  const header = [
    'Execução', 'Início', 'Ambiente', 'Objeto', 'Estado', 'Motivo da interrupção',
    'Entradas na massa', 'Conexões', 'Consultas por conexão', 'Aquecimento por conexão',
    'Timeout (s)', 'Consultas planejadas', 'Consultas validadas', 'Aquecimento concluído',
    'Janela medida (s)', 'Recorte', 'Tipo', 'Quantidade', 'TPS', 'Mínimo (ms)',
    'Média (ms)', 'P50 (ms)', 'P95 (ms)', 'P99 (ms)', 'Máximo (ms)'
  ];
  const context = [
    run.id, run.startedAt, run.runAlias, 'AUTCOM_RESERVA_MERCADO', run.phase, run.error,
    run.runSize, run.workers, run.iterations, run.warmup, run.timeout,
    run.planned, run.done, run.warmed, run.seconds
  ];
  const lines = [header];
  if (run.done && run.stats?.length) {
    for (const stat of run.stats) lines.push([...context, stat.scope, stat.label, ...stat.values]);
  } else {
    // Sem amostras, mantenha as latências vazias para não sugerir resposta instantânea.
    lines.push([...context, 'Geral', 'Total', run.done, ...Array(7).fill(null)]);
  }
  return '\uFEFF' + lines.map(row => row.map(loadCsvCell).join(';')).join('\r\n') + '\r\n';
}

function downloadLoadCsv(run) {
  if (!canExportLoad(run)) return;
  const blob = new Blob([loadCsv(run)], {type:'text/csv;charset=utf-8'});
  const link = document.createElement('a');
  link.href = URL.createObjectURL(blob);
  link.download = 'carga-reserva-' + run.startedAt.slice(0,19).replaceAll(':','-') +
      '-' + run.id.slice(0,8) + '.csv';
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(link.href), 1000);
}
