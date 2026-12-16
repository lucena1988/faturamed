(() => {
  const $ = s => document.querySelector(s);
  const esc = v => String(v ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'})[c]);
  const msg = (t, erro) => { if (t) fmUi.toast(t, erro ? 'erro' : 'sucesso'); };
  const fmtData = d => d ? new Date(d + 'T00:00').toLocaleDateString('pt-BR') : '';
  const hojeLocal = () => { const d = new Date(); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`; };
  const PERIODOS = {MANHA: 'Manhã', TARDE: 'Tarde', NOITE: 'Noite', INTEGRAL: 'Integral'};
  const PROCEDIMENTOS_SUGERIDOS = ['ECO', 'FETAL', 'AVALIAÇÃO', 'ECG', 'HOLTER', 'MAPA'];
  const CAMPOS_APRENDIZADO = [['convenio', 'CONVENIO'], ['plano', 'PLANO'], ['procedimento', 'PROCEDIMENTO'], ['medicoSolicitante', 'MEDICO_SOLICITANTE']];
  const CAMPOS_DIF = ['nrAtendimento', 'paciente', 'dataNascimento', 'prontuario', 'convenio', 'plano', 'procedimento', 'medicoSolicitante'];
  const CHAVE_RASCUNHO = 'faturamed-planilha-avulsa-rascunho-v1';

  let hospitais = [];
  let itens = [];
  let anexos = []; // [{url, nome, tipo}]
  let sessaoOcr = null;
  let dataPadraoAtual = '';
  let periodoPadraoAtual = '';
  let medicoPadraoAtual = '';
  let procedimentoPadraoAtual = '';
  let timerRascunho = null;

  async function api(url, opcoes = {}) {
    const r = await fetch(url, opcoes);
    if (r.status === 204) return null;
    const corpo = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(corpo.message || corpo.erro || corpo.detail || `Erro ${r.status}`);
    return corpo;
  }
  const json = (method, body) => ({method, headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)});
  const proteger = fn => async (...a) => { try { await fn(...a); } catch (e) { msg(e.message, true); } };

  // ---- cadastros para autocompletar e aprendizado por hospital ----
  async function carregarCadastros() {
    const [listaHosp, listaMed, listaEx] = await Promise.all([
      api('/api/hospitais').catch(() => []),
      api('/api/medicos').catch(() => []),
      api('/api/producao/exames').catch(() => [])
    ]);
    hospitais = (listaHosp || []).filter(x => x.ativo !== false);
    $('#sel-hospital').insertAdjacentHTML('beforeend', hospitais.map(h => `<option value="${h.id}">${esc(h.nome)}</option>`).join(''));
    const medNomes = (listaMed || []).filter(x => x.ativo !== false).map(m => m.nome);
    $('#lista-medicos').innerHTML = medNomes.map(n => `<option value="${esc(n)}"></option>`).join('');
    const procSet = new Set([...PROCEDIMENTOS_SUGERIDOS, ...(listaEx || []).filter(x => x.ativo !== false).map(e => e.nome)]);
    $('#lista-procedimentos').innerHTML = [...procSet].map(n => `<option value="${esc(n)}"></option>`).join('');
  }

  // ---- rascunho automatico no sessionStorage ----
  function agendarRascunho() {
    clearTimeout(timerRascunho);
    timerRascunho = setTimeout(guardarRascunho, 600);
  }
  function guardarRascunho() {
    const f = $('#cabecalho').elements;
    const itensLimpos = itens.map(({_ocrOrig, ...resto}) => resto);
    const dados = {
      quando: Date.now(),
      cabecalho: Object.fromEntries(['hospitalId', 'titulo', 'dataPadrao', 'periodoPadrao', 'medicoPadrao', 'procedimentoPadrao'].map(k => [k, f[k].value])),
      itens: itensLimpos
    };
    try {
      if (itensLimpos.length) sessionStorage.setItem(CHAVE_RASCUNHO, JSON.stringify(dados));
      else sessionStorage.removeItem(CHAVE_RASCUNHO);
    } catch (_) {}
  }
  function descartarRascunho() { try { sessionStorage.removeItem(CHAVE_RASCUNHO); } catch (_) {} }
  async function oferecerRascunho() {
    let r = null;
    try { r = JSON.parse(sessionStorage.getItem(CHAVE_RASCUNHO)); } catch (_) {}
    if (!r || !Array.isArray(r.itens) || !r.itens.length) return;
    const quando = new Date(r.quando).toLocaleString('pt-BR', {day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit'});
    const restaurar = await fmUi.confirmar({
      titulo: 'Recuperar planilha em andamento?',
      texto: `Encontramos uma leitura de ${quando} com ${r.itens.length} etiqueta(s) neste navegador.`,
      confirmar: 'Recuperar', cancelar: 'Começar limpa'
    });
    if (!restaurar) { descartarRascunho(); return; }
    const f = $('#cabecalho').elements;
    for (const [k, v] of Object.entries(r.cabecalho || {})) if (f[k]) f[k].value = v;
    sincronizarPadroesMemoria();
    itens = r.itens;
    renderItens();
    msg('Leitura recuperada.');
  }

  function sincronizarPadroesMemoria() {
    const f = $('#cabecalho').elements;
    dataPadraoAtual = f.dataPadrao.value || '';
    periodoPadraoAtual = f.periodoPadrao.value || '';
    medicoPadraoAtual = f.medicoPadrao.value || '';
    procedimentoPadraoAtual = f.procedimentoPadrao.value || '';
  }

  // ---- galeria e lightbox (identico a Lotes de producao) ----
  let lightboxIdx = -1;
  function renderGaleria() {
    const gal = $('#anexos-galeria');
    if (!anexos.length) { gal.innerHTML = ''; gal.hidden = true; return; }
    gal.innerHTML = anexos.map((p, idx) => {
      const ehPdf = p.tipo === 'application/pdf';
      return `<div class="prod-anexo-card" data-anexo-idx="${idx}">` +
        (ehPdf
          ? `<button type="button" class="prod-anexo-pdf" data-ver-anexo="${idx}" title="Clique para visualizar PDF">PDF</button>`
          : `<img src="${p.url}" alt="${esc(p.nome)}" data-ver-anexo="${idx}" title="Clique para ampliar">`) +
        `<span class="prod-anexo-nome" title="${esc(p.nome)}">${esc(p.nome)}</span>` +
        `<button type="button" class="prod-anexo-remover" data-rem-anexo="${idx}" title="Remover visualização" aria-label="Remover visualização">×</button>` +
        `</div>`;
    }).join('');
    gal.hidden = false;
  }

  function atualizarLightbox() {
    const lb = $('#foto-lightbox');
    const item = anexos[lightboxIdx];
    if (!item) { fecharLightbox(); return; }
    const img = $('#foto-lightbox-img');
    const pdfWrap = $('#foto-lightbox-pdf-wrap');
    const btnZoom = $('#foto-lightbox-zoom');
    const btnAbrir = $('#foto-lightbox-abrir');
    const contador = anexos.length > 1 ? ` (${lightboxIdx + 1}/${anexos.length})` : '';
    $('#foto-lightbox-titulo').textContent = item.nome + contador;
    lb.classList.remove('zoom');
    btnZoom.textContent = 'Ampliar';
    $('#foto-lightbox-prev').hidden = anexos.length <= 1;
    $('#foto-lightbox-next').hidden = anexos.length <= 1;
    if (item.tipo === 'application/pdf') {
      img.hidden = true; img.removeAttribute('src'); btnZoom.hidden = true;
      btnAbrir.href = item.url; btnAbrir.hidden = false;
      pdfWrap.hidden = false;
      const iframe = document.createElement('iframe');
      iframe.className = 'prod-lightbox-pdf';
      iframe.title = item.nome || 'Visualização do PDF';
      iframe.src = item.url;
      pdfWrap.replaceChildren(iframe);
    } else {
      pdfWrap.hidden = true; pdfWrap.innerHTML = ''; btnAbrir.hidden = true; btnAbrir.removeAttribute('href');
      btnZoom.hidden = false; img.hidden = false; img.src = item.url; img.alt = item.nome;
    }
  }
  function abrirLightbox(idx) {
    if (!anexos.length) return;
    lightboxIdx = Math.max(0, Math.min(anexos.length - 1, idx));
    $('#foto-lightbox').hidden = false;
    document.body.style.overflow = 'hidden';
    atualizarLightbox();
    $('#foto-lightbox-fechar').focus();
  }
  function fecharLightbox() {
    const lb = $('#foto-lightbox');
    if (!lb || lb.hidden) return;
    lb.hidden = true; lb.classList.remove('zoom');
    const img = $('#foto-lightbox-img'); img.removeAttribute('src'); img.hidden = false;
    const pdfWrap = $('#foto-lightbox-pdf-wrap'); pdfWrap.innerHTML = ''; pdfWrap.hidden = true;
    document.body.style.overflow = '';
    lightboxIdx = -1;
  }
  function alternarZoomLightbox() {
    if (anexos[lightboxIdx]?.tipo === 'application/pdf') return;
    const ativo = $('#foto-lightbox').classList.toggle('zoom');
    $('#foto-lightbox-zoom').textContent = ativo ? 'Ajustar à tela' : 'Ampliar';
  }
  function navegarLightbox(delta) {
    if (anexos.length <= 1) return;
    lightboxIdx = (lightboxIdx + delta + anexos.length) % anexos.length;
    atualizarLightbox();
  }

  // ---- frases animadas de carregamento (mesma experiencia do Lotes de producao) ----
  const FRASES_OCR = [
    'Estou tentando ler estas etiquetas…',
    'Decifrando essas etiquetas…',
    'Acho que a impressora estava com o toner fraco nesse dia. Mas vai dar certo!',
    'Caraca… colaram tudo torto! Vamos lá!',
    'Passando a lupa no código de barras… calma que ele sai!',
    'Conferindo se o número do atendimento não está tímido hoje…',
    'Ajeitando os óculos para ler a etiqueta lá do cantinho…',
    'Separando atendimento por atendimento com carinho…',
    'Fazendo mágica para transformar foto do caderno em planilha certinha…',
    'Lendo mais rápido que letra de receita médica… prometo!'
  ];
  function iniciarCarregamentoOcr(progressoInicial) {
    let pos = Math.floor(Math.random() * FRASES_OCR.length);
    const fecharCubo = window.fmTatil?.carregando(FRASES_OCR[pos]);
    const caixa = document.querySelector('.tt-carregando > div');
    const fraseEl = caixa?.querySelector('span:last-child');
    let progEl = null;
    if (fraseEl) {
      fraseEl.classList.add('prod-ocr-frase');
      progEl = document.createElement('small');
      progEl.className = 'prod-ocr-progresso';
      progEl.textContent = progressoInicial || '';
      caixa.append(progEl);
    }
    let timerTroca = null;
    const intervalo = setInterval(() => {
      if (!fraseEl) return;
      pos = (pos + 1) % FRASES_OCR.length;
      fraseEl.classList.add('trocando');
      timerTroca = setTimeout(() => {
        fraseEl.textContent = FRASES_OCR[pos];
        fraseEl.classList.remove('trocando');
      }, 300);
    }, 4500);
    return {
      progresso(txt) { if (progEl) progEl.textContent = txt || ''; },
      fechar() { clearInterval(intervalo); clearTimeout(timerTroca); fecharCubo?.(); }
    };
  }

  // ---- renderizacao da tabela ----
  function opcoesPeriodo(atual) {
    return `<option value="">—</option>` + Object.entries(PERIODOS)
      .map(([k, v]) => `<option value="${k}" ${atual === k ? 'selected' : ''}>${v}</option>`).join('');
  }

  function renderItens() {
    const vistos = new Map();
    $('#itens').innerHTML = itens.map((it, i) => {
      const n = (vistos.get(it.nrAtendimento) || 0) + 1;
      if (it.nrAtendimento) vistos.set(it.nrAtendimento, n);
      const classes = [it.pendenteRevisao ? 'pendente' : '', n > 1 ? 'repetido' : ''].join(' ');
      return `<tr class="${classes}" data-i="${i}">
        <td>${i + 1}${n > 1 ? `<small class="prod-rep" title="Atendimento repetido nesta planilha: ${n}ª linha">${n}ª</small>` : ''}</td>
        <td><input data-campo="nrAtendimento" value="${esc(it.nrAtendimento)}"></td>
        <td><input type="date" data-campo="data" value="${esc(it.data)}"></td>
        <td><select data-campo="periodo">${opcoesPeriodo(it.periodo)}</select></td>
        <td><input data-campo="convenio" value="${esc(it.convenio)}"></td>
        <td><input data-campo="paciente" value="${esc(it.paciente)}"></td>
        <td><input data-campo="procedimento" list="lista-procedimentos" value="${esc(it.procedimento)}"></td>
        <td><input data-campo="medico" list="lista-medicos" value="${esc(it.medico)}"></td>
        <td><input data-campo="plano" value="${esc(it.plano)}"></td>
        <td><input data-campo="prontuario" value="${esc(it.prontuario)}"></td>
        <td><input data-campo="dataNascimento" value="${esc(it.dataNascimento)}"></td>
        <td><input data-campo="dataHoraAtendimento" value="${esc(it.dataHoraAtendimento)}"></td>
        <td><input data-campo="medicoSolicitante" value="${esc(it.medicoSolicitante)}"></td>
        <td>
          ${it.pendenteRevisao ? `<button type="button" class="text-button" data-ok title="Marcar linha como conferida" aria-label="Marcar como conferida">${fmUi.icone('ok')}</button>` : ''}
          <button type="button" class="text-button" data-duplicar title="Duplicar linha (ex.: ECO + Avaliação no mesmo atendimento)" aria-label="Duplicar linha">+</button>
          <button type="button" class="text-button prod-perigo" data-remover title="Remover linha" aria-label="Remover linha">${fmUi.icone('fechar')}</button>
        </td>
      </tr>`;
    }).join('') || fmUi.vazio(14, {
      titulo: 'Nenhuma etiqueta lida ainda',
      texto: 'Envie fotos do caderno ou PDFs acima, ou use o leitor de código de barras.'
    });

    const pend = itens.filter(i => i.pendenteRevisao).length;
    const datas = [...new Set(itens.map(i => i.data).filter(Boolean))].sort();
    const resumoDatas = datas.length > 1 ? ` · ${datas.length} datas (${fmtData(datas[0])} a ${fmtData(datas[datas.length - 1])})` : '';
    $('#contagem').textContent = `${itens.length} etiqueta(s) em ${vistos.size} atendimento(s)${resumoDatas}${pend ? ` · ${pend} para revisar` : ''}`;
    $('#btn-exportar').disabled = !itens.length;
    agendarRascunho();
  }

  function novoItem(nr) {
    const f = $('#cabecalho').elements;
    return {
      nrAtendimento: nr || '',
      data: f.dataPadrao.value || '',
      periodo: f.periodoPadrao.value || '',
      convenio: '',
      paciente: '',
      procedimento: f.procedimentoPadrao.value || '',
      medico: f.medicoPadrao.value || '',
      plano: '',
      prontuario: '',
      dataNascimento: '',
      dataHoraAtendimento: '',
      medicoSolicitante: '',
      pendenteRevisao: true
    };
  }

  async function adicionarRapido(e) {
    e.preventDefault();
    const campo = e.target.elements.nr;
    const nr = campo.value.replace(/\s/g, '');
    if (!nr) return;
    const existente = itens.find(i => i.nrAtendimento === nr);
    const item = novoItem(nr);
    if (existente) {
      for (const k of ['data', 'periodo', 'convenio', 'paciente', 'medico', 'plano', 'prontuario', 'dataNascimento', 'dataHoraAtendimento', 'medicoSolicitante']) {
        item[k] = existente[k];
      }
      item.procedimento = '';
    }
    itens.push(item);
    campo.value = '';
    renderItens();
    msg(existente ? `Atendimento ${nr} duplicado (dados copiados; informe o procedimento).` : `Atendimento ${nr} adicionado.`);
    campo.focus();
  }

  async function lerFotos(e) {
    const arquivos = Array.from(e.target.files || []);
    if (!arquivos.length) return;
    for (const arquivo of arquivos) {
      const tipo = arquivo.type || (arquivo.name?.toLowerCase().endsWith('.pdf') ? 'application/pdf' : 'image/jpeg');
      const fonte = tipo === 'application/pdf' && arquivo.type !== 'application/pdf'
        ? new Blob([arquivo], {type: 'application/pdf'}) : arquivo;
      anexos.push({url: URL.createObjectURL(fonte), nome: arquivo.name || 'anexo', tipo});
    }
    renderGaleria();

    const rotulo = $('#btn-foto');
    rotulo.classList.add('carregando');
    rotulo.querySelector('.fm-ico')?.replaceWith(Object.assign(document.createElement('span'), {className: 'fm-spinner'}));
    $('#foto').disabled = true;

    const f = $('#cabecalho').elements;
    const hospitalId = f.hospitalId.value;
    let totalLidas = 0, totalPend = 0, totalBarcodes = 0, totalCorrecoes = 0, totalTempo = 0;
    let motor = '';
    const erros = [];

    try {
      const carregamento = iniciarCarregamentoOcr(
        arquivos.length > 1 ? `Arquivo 1 de ${arquivos.length} · ${arquivos[0].name || 'arquivo'}` : (arquivos[0].name || ''));
      try {
        for (let idx = 0; idx < arquivos.length; idx++) {
          const arquivo = arquivos[idx];
          const progresso = arquivos.length > 1 ? ` (${idx + 1}/${arquivos.length})` : '';
          rotulo.querySelector('span').textContent = `Lendo${progresso}…`;
          $('#ocr-aviso').textContent = `Lendo ${arquivo.name || 'arquivo'}${progresso}…`;
          carregamento.progresso(
            arquivos.length > 1 ? `Arquivo ${idx + 1} de ${arquivos.length} · ${arquivo.name || 'arquivo'}` : (arquivo.name || ''));
          const fd = new FormData();
          fd.append('arquivo', arquivo);
          if (hospitalId) fd.append('hospitalId', hospitalId);
          try {
            const r = await api('/api/producao/ocr', {method: 'POST', body: fd});
            const lidos = Array.isArray(r.itens) ? r.itens : [];
            const dataPadrao = f.dataPadrao.value || '';
            const periodoPadrao = f.periodoPadrao.value || (r.cabecalho?.periodo || '');
            const medicoPadrao = f.medicoPadrao.value || '';
            const procPadrao = f.procedimentoPadrao.value || (r.cabecalho?.tipoAgenda || '');
            for (const it of lidos) {
              const linha = {
                nrAtendimento: it.nrAtendimento || '',
                data: it.dataRealizacao || dataPadrao,
                periodo: periodoPadrao,
                convenio: it.convenio || '',
                paciente: it.paciente || '',
                procedimento: it.procedimento || procPadrao,
                medico: medicoPadrao,
                plano: it.plano || '',
                prontuario: it.prontuario || '',
                dataNascimento: it.dataNascimento || '',
                dataHoraAtendimento: it.dataHoraAtendimento || '',
                medicoSolicitante: it.medicoSolicitante || '',
                pendenteRevisao: !!it.pendenteRevisao
              };
              linha._ocrOrig = Object.fromEntries(CAMPOS_DIF.map(c => [c, String(linha[c] || '').trim()]));
              itens.push(linha);
            }
            totalLidas += lidos.length;
            totalPend += lidos.filter(i => i.pendenteRevisao).length;
            if (r.metadados) {
              if (r.metadados.motor) motor = r.metadados.motor;
              totalBarcodes += Number(r.metadados.barcodesLidos || 0);
              totalCorrecoes += Number(r.metadados.correcoesAutomaticas || 0);
              totalTempo += Number(r.metadados.tempoMs || 0);
            }
          } catch (err) {
            erros.push(`${arquivo.name || 'arquivo'}: ${err.message}`);
          }
        }
      } finally {
        carregamento.fechar();
      }

      if (totalLidas > 0) {
        if (!sessaoOcr) sessaoOcr = {motor, etiquetasLidas: 0, barcodesLidos: 0, correcoesAutomaticas: 0, tempoMs: 0};
        if (motor) sessaoOcr.motor = motor;
        sessaoOcr.etiquetasLidas += totalLidas;
        sessaoOcr.barcodesLidos += totalBarcodes;
        sessaoOcr.correcoesAutomaticas += totalCorrecoes;
        sessaoOcr.tempoMs += totalTempo;
      }

      const detalhes = [];
      if (totalPend) detalhes.push(`${totalPend} para revisar (amarelo)`);
      if (totalBarcodes) detalhes.push(`${totalBarcodes} código(s) de barras`);
      if (totalCorrecoes) detalhes.push(`${totalCorrecoes} ajuste(s) automático(s)`);
      if (totalTempo > 0) detalhes.push(`${(totalTempo / 1000).toFixed(1)}s`);
      const sufixo = detalhes.length ? ` · ${detalhes.join(' · ')}` : '';
      if (erros.length && !totalLidas) {
        $('#ocr-aviso').textContent = erros.join(' | ') + ' Você pode digitar as etiquetas ao lado.';
        msg(erros[0], true);
      } else {
        $('#ocr-aviso').textContent = `${totalLidas} etiqueta(s) lida(s)${arquivos.length > 1 ? ` em ${arquivos.length} arquivo(s)` : ''}${sufixo}.${erros.length ? ' Erros: ' + erros.join('; ') : ' Confira e clique em Baixar planilha (.xlsx).'}`;
        if (erros.length) msg(erros[0], true);
      }
      renderItens();
    } finally {
      rotulo.classList.remove('carregando');
      rotulo.querySelector('.fm-spinner')?.insertAdjacentHTML('afterend', fmUi.icone('camera'));
      rotulo.querySelector('.fm-spinner')?.remove();
      rotulo.querySelector('span').textContent = 'Ler fotos ou PDF';
      $('#foto').disabled = false;
      $('#foto').value = '';
    }
  }

  async function enviarFeedbackOcr() {
    if (!sessaoOcr || !sessaoOcr.etiquetasLidas) return;
    const snapshot = sessaoOcr;
    sessaoOcr = null;
    let semAjuste = 0, camposCorrigidos = 0;
    const correcoes = [];
    for (const it of itens) {
      if (!it._ocrOrig) continue;
      let mudou = false;
      for (const c of CAMPOS_DIF) {
        if ((it._ocrOrig[c] || '') !== String(it[c] || '').trim()) { mudou = true; camposCorrigidos++; }
      }
      if (!mudou) semAjuste++;
      for (const [prop, campo] of CAMPOS_APRENDIZADO) {
        const antes = it._ocrOrig[prop] || '';
        const depois = String(it[prop] || '').trim();
        if (antes && depois && antes !== depois) correcoes.push({campo, origem: antes, correto: depois});
      }
    }
    try {
      const hVal = $('#sel-hospital').value;
      await api('/api/producao/ocr/feedback', json('POST', {
        loteId: null,
        hospitalId: hVal ? +hVal : null,
        motor: snapshot.motor || '',
        etiquetasLidas: snapshot.etiquetasLidas,
        etiquetasFinais: itens.length,
        etiquetasSemAjuste: semAjuste,
        camposCorrigidos,
        barcodesLidos: snapshot.barcodesLidos,
        correcoesAutomaticas: snapshot.correcoesAutomaticas,
        tempoMs: snapshot.tempoMs,
        correcoes
      }));
    } catch (_) {}
  }

  async function exportarPlanilha() {
    if (!itens.length) { msg('Adicione ao menos uma etiqueta antes de baixar.', true); return; }
    const f = $('#cabecalho').elements;
    const hospNome = hospitais.find(h => String(h.id) === String(f.hospitalId.value))?.nome || '';
    const pedido = {
      titulo: f.titulo.value || '',
      hospital: hospNome,
      incluirColunasValor: $('#opt-colunas-valor').checked,
      incluirDetalhesExtras: $('#opt-detalhes-extras').checked,
      separarPorGrupo: $('#opt-separar-grupo').checked,
      linhas: itens.map(it => ({
        data: it.data || '',
        nrAtendimento: it.nrAtendimento || '',
        periodo: it.periodo || '',
        convenio: it.convenio || '',
        paciente: it.paciente || '',
        procedimento: it.procedimento || '',
        medico: it.medico || '',
        plano: it.plano || '',
        prontuario: it.prontuario || '',
        dataNascimento: it.dataNascimento || '',
        dataHoraAtendimento: it.dataHoraAtendimento || '',
        medicoSolicitante: it.medicoSolicitante || ''
      }))
    };
    const btn = $('#btn-exportar');
    const pronto = fmUi.carregando(btn, 'Gerando Excel…');
    try {
      const r = await fetch('/api/producao/planilha-avulsa/exportar', json('POST', pedido));
      if (!r.ok) {
        const erro = await r.json().catch(() => ({}));
        throw new Error(erro.message || erro.erro || `Erro ${r.status}`);
      }
      const blob = await r.blob();
      const disp = r.headers.get('Content-Disposition') || '';
      const match = disp.match(/filename="([^"]+)"/);
      const nome = match ? match[1] : `producao-${hojeLocal()}.xlsx`;
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url; a.download = nome; document.body.append(a); a.click(); a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 5000);
      enviarFeedbackOcr();
      msg(`Planilha ${nome} baixada (${itens.length} etiqueta(s)).`);
    } finally {
      pronto();
    }
  }

  // ---- colunas opcionais ----
  function configurarColunas() {
    const OPCIONAIS = [[9, 'Plano'], [10, 'Prontuário'], [11, 'Nascimento'], [12, 'Data/hora'], [13, 'Solicitante']];
    const chave = 'faturamed-planilha-avulsa-colunas-v1';
    const padrao = OPCIONAIS.map(([n]) => n);
    let ocultas;
    try { ocultas = new Set(JSON.parse(localStorage.getItem(chave)) ?? padrao); } catch (_) { ocultas = new Set(padrao); }
    const estilo = document.createElement('style');
    document.head.append(estilo);
    const aplicar = () => {
      estilo.textContent = [...ocultas].map(n => `.prod-tabela-avulsa :is(th, td):nth-child(${n}) { display: none; }`).join('\n');
      try { localStorage.setItem(chave, JSON.stringify([...ocultas])); } catch (_) {}
    };
    $('#colunas').innerHTML = OPCIONAIS.map(([n, nome]) => `<label><input type="checkbox" value="${n}" ${ocultas.has(n) ? '' : 'checked'}>${nome}</label>`).join('');
    $('#colunas').addEventListener('change', e => { const n = +e.target.value; e.target.checked ? ocultas.delete(n) : ocultas.add(n); aplicar(); });
    aplicar();
  }

  // ---- edicao em bloco ----
  function aplicarBloco(de, ate) {
    if (!itens.length) { msg('Nenhuma etiqueta na tabela para alterar.', true); return; }
    const data = $('#bloco-data').value || '';
    const periodo = $('#bloco-periodo').value || '';
    const medico = $('#bloco-medico').value.trim();
    const procedimento = $('#bloco-procedimento').value.trim();
    if (!data && !periodo && !medico && !procedimento) {
      msg('Informe ao menos um campo (data, período, médico ou procedimento) para aplicar.', true);
      return;
    }
    const ini = Math.max(1, Math.min(itens.length, de));
    const fim = Math.max(1, Math.min(itens.length, ate));
    if (ini > fim) { msg('A linha inicial deve ser menor ou igual à linha final.', true); return; }
    for (let i = ini - 1; i < fim; i++) {
      if (data) itens[i].data = data;
      if (periodo) itens[i].periodo = periodo === '__LIMPAR__' ? '' : periodo;
      if (medico) itens[i].medico = medico;
      if (procedimento) itens[i].procedimento = procedimento;
    }
    renderItens();
    $('#box-bloco').open = false;
    msg(ini === 1 && fim === itens.length
      ? `Alteração aplicada a todas as ${itens.length} etiqueta(s).`
      : `Alteração aplicada às linhas ${ini} a ${fim}.`);
  }

  // ---- eventos ----
  document.addEventListener('click', e => document.querySelectorAll('.prod-colunas[open]').forEach(d => { if (!d.contains(e.target)) d.open = false; }));
  $('#rapido').addEventListener('submit', proteger(adicionarRapido));
  $('#foto').addEventListener('change', proteger(lerFotos));
  $('#anexos-galeria').addEventListener('click', e => {
    const ver = e.target.closest('[data-ver-anexo]');
    if (ver) { abrirLightbox(+ver.dataset.verAnexo); return; }
    const rem = e.target.closest('[data-rem-anexo]');
    if (rem) {
      const idx = +rem.dataset.remAnexo;
      const removido = anexos.splice(idx, 1)[0];
      if (removido?.url) URL.revokeObjectURL(removido.url);
      renderGaleria();
    }
  });
  $('#foto-lightbox-fechar').addEventListener('click', fecharLightbox);
  $('#foto-lightbox-zoom').addEventListener('click', alternarZoomLightbox);
  $('#foto-lightbox-img').addEventListener('click', alternarZoomLightbox);
  $('#foto-lightbox-prev').addEventListener('click', () => navegarLightbox(-1));
  $('#foto-lightbox-next').addEventListener('click', () => navegarLightbox(1));
  $('#foto-lightbox-palco').addEventListener('click', e => { if (e.target === e.currentTarget) fecharLightbox(); });
  $('#foto-lightbox').addEventListener('click', e => { if (e.target === e.currentTarget) fecharLightbox(); });
  window.addEventListener('keydown', e => {
    if ($('#foto-lightbox').hidden) return;
    if (e.key === 'Escape') { e.preventDefault(); e.stopImmediatePropagation(); fecharLightbox(); }
    else if (e.key === 'ArrowLeft') { e.preventDefault(); navegarLightbox(-1); }
    else if (e.key === 'ArrowRight') { e.preventDefault(); navegarLightbox(1); }
  }, true);

  // alterar campos padrao do cabecalho propaga so para linhas que ainda usavam o padrao anterior
  const cab = $('#cabecalho').elements;
  cab.dataPadrao.addEventListener('change', e => {
    const nova = e.target.value || '';
    for (const it of itens) {
      if (nova) { if (!it.data || it.data === dataPadraoAtual) it.data = nova; }
      else if (dataPadraoAtual && it.data === dataPadraoAtual) it.data = '';
    }
    dataPadraoAtual = nova;
    renderItens();
  });
  cab.periodoPadrao.addEventListener('change', e => {
    const novo = e.target.value || '';
    for (const it of itens) { if (!it.periodo || it.periodo === periodoPadraoAtual) it.periodo = novo; }
    periodoPadraoAtual = novo;
    renderItens();
  });
  cab.medicoPadrao.addEventListener('change', e => {
    const novo = e.target.value || '';
    for (const it of itens) { if (!it.medico || it.medico === medicoPadraoAtual) it.medico = novo; }
    medicoPadraoAtual = novo;
    renderItens();
  });
  cab.procedimentoPadrao.addEventListener('change', e => {
    const novo = e.target.value || '';
    for (const it of itens) { if (!it.procedimento || it.procedimento === procedimentoPadraoAtual) it.procedimento = novo; }
    procedimentoPadraoAtual = novo;
    renderItens();
  });

  $('#itens').addEventListener('input', e => {
    const tr = e.target.closest('tr[data-i]');
    if (!tr || !e.target.dataset.campo) return;
    itens[+tr.dataset.i][e.target.dataset.campo] = e.target.value;
    agendarRascunho();
  });
  $('#itens').addEventListener('change', e => {
    const tr = e.target.closest('tr[data-i]');
    if (!tr || !e.target.dataset.campo) return;
    itens[+tr.dataset.i][e.target.dataset.campo] = e.target.value;
    if (e.target.dataset.campo === 'data' || e.target.dataset.campo === 'nrAtendimento') renderItens();
    else agendarRascunho();
  });
  $('#itens').addEventListener('click', e => {
    const tr = e.target.closest('tr[data-i]');
    if (!tr) return;
    const i = +tr.dataset.i;
    if (e.target.closest('[data-remover]')) { itens.splice(i, 1); renderItens(); }
    else if (e.target.closest('[data-ok]')) { itens[i].pendenteRevisao = false; renderItens(); }
    else if (e.target.closest('[data-duplicar]')) {
      const copia = {...itens[i], _ocrOrig: undefined, pendenteRevisao: false};
      itens.splice(i + 1, 0, copia);
      renderItens();
      msg(`Linha ${i + 1} duplicada — ajuste o procedimento na linha ${i + 2}.`);
    }
  });

  $('#box-bloco').addEventListener('toggle', e => {
    if (!e.target.open) return;
    $('#bloco-de').max = Math.max(1, itens.length);
    $('#bloco-ate').max = Math.max(1, itens.length);
    if (!$('#bloco-de').value || +$('#bloco-de').value > itens.length) $('#bloco-de').value = 1;
    $('#bloco-ate').value = Math.max(1, itens.length);
  });
  $('#btn-bloco-aplicar').addEventListener('click', () => aplicarBloco(+$('#bloco-de').value, +$('#bloco-ate').value));
  $('#btn-bloco-todas').addEventListener('click', () => aplicarBloco(1, itens.length));
  $('#btn-exportar').addEventListener('click', proteger(exportarPlanilha));
  $('#btn-foco').addEventListener('click', () => window.fmEfeitos?.foco());
  $('#btn-limpar').addEventListener('click', proteger(async () => {
    if (!itens.length && !anexos.length) return;
    if (!(await fmUi.confirmar({titulo: 'Limpar esta planilha?', texto: 'Todas as etiquetas e fotos carregadas nesta tela serão removidas.', confirmar: 'Limpar tudo', perigo: true}))) return;
    for (const a of anexos) if (a.url) URL.revokeObjectURL(a.url);
    anexos = []; itens = []; sessaoOcr = null;
    descartarRascunho();
    $('#ocr-aviso').textContent = '';
    renderGaleria(); renderItens();
    msg('Planilha limpa.');
  }));

  proteger(async () => {
    configurarColunas();
    cab.dataPadrao.value = hojeLocal();
    sincronizarPadroesMemoria();
    await carregarCadastros();
    const ocr = await api('/api/producao/ocr/status').catch(() => ({disponivel: false}));
    if (!ocr.disponivel) $('#ocr-aviso').textContent = 'Leitura automática desligada no servidor. Lance as etiquetas manualmente ou com o leitor.';
    renderItens();
    await oferecerRascunho();
    $('#rapido input').focus();
  })();
})();
