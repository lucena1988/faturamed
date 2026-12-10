(() => {
  const $ = s => document.querySelector(s);
  const CAMPOS = ['nrAtendimento', 'dataHoraAtendimento', 'paciente', 'dataNascimento', 'prontuario', 'convenio', 'plano', 'carteirinha', 'guia', 'senha', 'procedimento', 'medicoSolicitante'];
  const STATUS = {RASCUNHO: 'Rascunho', CONFERIDO: 'Conferido', ENVIADO: 'Enviado'};
  const SENSIVEIS = new Set(['carteirinha', 'guia', 'senha']);
  const PERIODOS = {MANHA: 'Manhã', TARDE: 'Tarde', NOITE: 'Noite', INTEGRAL: 'Integral'};
  let lote = null; // {id, versao, status}
  let itens = [];
  let valores = {}; // itemId -> prévia do valor (rateio da agenda)
  const moeda = v => v == null ? '—' : Number(v).toLocaleString('pt-BR', {style: 'currency', currency: 'BRL'});
  async function carregarValores() {
    valores = {};
    if (lote?.id) try { valores = await api(`/api/producao/lotes/${lote.id}/valores`) || {}; } catch (_) {}
    renderItens();
  }
  let duplicados = new Map();
  let fotosPendentes = []; // [{file, url, nome, tipo}]
  let anexosSalvos = [];   // [{id, nomeArquivo, tipo, criadoEm}]
  let legadoTemFoto = false;
  let sessaoOcr = null;
  const CAMPOS_APRENDIZADO = [['convenio', 'CONVENIO'], ['plano', 'PLANO'], ['procedimento', 'PROCEDIMENTO'], ['medicoSolicitante', 'MEDICO_SOLICITANTE']];
  const CAMPOS_DIF = ['nrAtendimento', 'paciente', 'dataNascimento', 'prontuario', 'convenio', 'plano', 'carteirinha', 'guia', 'senha', 'procedimento', 'medicoSolicitante'];
  let exibirFaltas = false; // liga o destaque de problemas após a 1ª tentativa de conferir
  let medicos = [];
  let exames = [];
  let dataPadraoAtual = '';
  const selMedicos = new Set();
  const selExames = new Set();
  const fmtData = d => d ? new Date(d + 'T00:00').toLocaleDateString('pt-BR') : '';
  const hojeLocal = () => { const d = new Date(); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`; };

  const esc = v => String(v ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'})[c]);
  const sem = s => String(s || '').normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase();
  const msg = (t, erro) => { if (t) fmUi.toast(t, erro ? 'erro' : 'sucesso'); };
  const COR_STATUS = {RASCUNHO: 'cinza', CONFERIDO: 'azul', ENVIADO: 'verde'};
  async function api(url, opcoes = {}) {
    const r = await fetch(url, opcoes);
    if (r.status === 204) return null;
    const corpo = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(corpo.message || corpo.erro || corpo.detail || `Erro ${r.status}`);
    return corpo;
  }
  const json = (method, body) => ({method, headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)});
  const nomeMedico = id => medicos.find(m => m.id === id)?.nome || '';
  const nomeExame = id => exames.find(e => e.id === id)?.nome || '';

  async function carregarCadastros() {
    const [hospitais, listaMedicos, listaExames] = await Promise.all([api('/api/hospitais'), api('/api/medicos'), api('/api/producao/exames')]);
    medicos = listaMedicos.filter(m => m.ativo !== false);
    exames = listaExames.filter(e => e.ativo !== false);
    $('#filtro-exame').insertAdjacentHTML('beforeend', exames.map(e => `<option value="${Number(e.id)}">${esc(e.nome)}</option>`).join(''));
    const opts = lista => lista.filter(x => x.ativo !== false).map(x => `<option value="${x.id}">${esc(x.nome)}</option>`).join('');
    document.querySelectorAll('[data-hospitais]').forEach(s => s.insertAdjacentHTML('beforeend', opts(hospitais)));
    document.querySelectorAll('[data-medicos]').forEach(s => s.insertAdjacentHTML('beforeend', opts(medicos)));
  }

  // ---- seleção múltipla (médicos / exames) ----
  function renderMulti(det, lista, selecionados, rotuloVazio) {
    const busca = sem(det.querySelector('[data-busca]').value);
    det.querySelector('[data-opcoes]').innerHTML = lista.filter(x => !busca || sem(x.nome).includes(busca) || selecionados.has(x.id))
      .map(x => `<label><input type="checkbox" value="${x.id}" ${selecionados.has(x.id) ? 'checked' : ''}>${esc(x.nome)}</label>`).join('')
      || '<p class="prod-dica">Nada encontrado.</p>';
    const nomes = lista.filter(x => selecionados.has(x.id)).map(x => x.nome);
    det.querySelector('summary').textContent = nomes.length ? (nomes.length > 2 ? `${nomes.length} selecionados: ${nomes.join(', ')}` : nomes.join(', ')) : rotuloVazio;
    det.querySelector('summary').title = nomes.join(', ');
  }
  const renderMedicos = () => renderMulti($('#sel-medicos'), medicos, selMedicos, 'Selecione');
  const renderExames = () => renderMulti($('#sel-exames'), exames, selExames, 'Selecione');
  function ligarMulti(det, selecionados, render) {
    det.querySelector('[data-busca]').addEventListener('input', render);
    det.querySelector('[data-opcoes]').addEventListener('change', e => {
      const id = +e.target.value;
      e.target.checked ? selecionados.add(id) : selecionados.delete(id);
      render(); renderItens();
    });
  }
  document.addEventListener('click', e => document.querySelectorAll('.prod-multi details[open], .prod-colunas[open]').forEach(d => { if (!d.contains(e.target)) d.open = false; }));

  async function adicionarExame() {
    const campo = $('#novo-exame');
    if (!campo.value.trim()) return;
    const novo = await api('/api/producao/exames', json('POST', {nome: campo.value}));
    exames.push(novo); exames.sort((a, b) => a.nome.localeCompare(b.nome));
    selExames.add(novo.id); campo.value = '';
    renderExames(); renderItens();
  }

  async function listar() {
    const p = new URLSearchParams([...new FormData($('#filtros'))].filter(([, v]) => v));
    $('#lotes').innerHTML = fmUi.esqueleto(10, 3);
    selecionados.clear(); atualizarSelecao();
    const lotes = await api('/api/producao/lotes?' + p);
    renderCards(lotes, p.toString() !== '');
    lotesAtuais = lotes;
    $('#lotes').innerHTML = lotes.length ? lotes.map(l => {
      const multiData = l.dataInicio && l.dataFim && l.dataInicio !== l.dataFim;
      const textoData = multiData ? `${fmtData(l.dataInicio)} a ${fmtData(l.dataFim)}` : fmtData(l.dataProducao);
      const tituloData = multiData ? `title="Lote com exames de várias datas (data padrão: ${fmtData(l.dataProducao)})"` : '';
      return `<tr data-id="${l.id}" tabindex="0">
      <td class="pl-sel">${l.status === 'CONFERIDO' ? `<input type="checkbox" data-sel="${l.id}" aria-label="Selecionar lote de ${fmtData(l.dataProducao)}">` : ''}</td>
      <td ${tituloData}>${textoData}</td><td>${PERIODOS[l.periodo] || l.periodo}</td>
      <td>${esc(l.hospital)}</td><td>${window.fmTatil ? fmTatil.pessoas(l.medicos) : esc(l.medicos)}</td><td>${esc(l.exames)}</td><td class="fm-num">${l.itens}</td>
      <td class="fm-num">${l.pendentes ? fmUi.status(l.pendentes, 'ambar') : '0'}</td><td>${fmUi.status(STATUS[l.status], COR_STATUS[l.status])}</td>
      <td>${l.status === 'ENVIADO' && l.fechamentoId ? `<a class="secondary-button pl-planilha" href="/api/producao/fechamentos/${Number(l.fechamentoId)}/planilha" title="Baixar planilha consolidada do fechamento nº ${Number(l.fechamentoId)}">Planilha #${Number(l.fechamentoId)}</a>` : ''}</td></tr>`;
    }).join('')
      : fmUi.vazio(10, p.toString()
        ? {titulo: 'Nenhum lote com esses filtros', texto: 'Ajuste o período, hospital ou status.', icone: 'busca'}
        : {titulo: 'Nenhum lote lançado ainda', texto: 'Lance o primeiro lote com as etiquetas recebidas do hospital.'});
  }

  function renderCards(lotes, filtrado) {
    const soma = (lista, f) => lista.reduce((t, l) => t + f(l), 0);
    const por = s => lotes.filter(l => l.status === s);
    const cards = [
      ['RASCUNHO', 'rascunho', 'Em rascunho', por('RASCUNHO').length, `${soma(por('RASCUNHO'), l => l.pendentes)} etiqueta(s) pendente(s)`],
      ['CONFERIDO', 'check', 'Conferidos, aguardando fechamento', por('CONFERIDO').length, `${soma(por('CONFERIDO'), l => l.itens)} etiqueta(s)`],
      ['ENVIADO', 'enviado', 'Enviados em fechamento', por('ENVIADO').length, `${soma(por('ENVIADO'), l => l.itens)} etiqueta(s)`],
      ['', 'etiqueta', 'Total de etiquetas', soma(lotes, l => l.itens), `${lotes.length} lote(s)${filtrado ? ' no filtro' : ''}`]];
    const ef = window.fmEfeitos;
    const etiquetasMes = ef ? ef.porMes(lotes, l => l.dataProducao, l => l.itens) : [];
    const pendentes = soma(por('RASCUNHO'), l => l.pendentes);
    // cards simples: sem bento, borda animada nem minigrafico (pedido do usuario)
    $('#cards').innerHTML = cards.map(([st, icone, rotulo, valor, sub]) => fmUi.card({icone, rotulo, valor: String(valor), sub, zerado: !valor,
      atributos: st ? `data-status="${st}" tabindex="0" role="button" title="Filtrar por este status"` : ''})).join('')
      .replaceAll('<div class="fm-card" data-status', '<div class="fm-card clicavel" data-status').replaceAll('<div class="fm-card zerado" data-status', '<div class="fm-card zerado clicavel" data-status');
  }

  function mostrar(view) { fecharLightbox(); if (view === 'lista') sujo = false; $('#view-lista').hidden = view !== 'lista'; $('#view-lote').hidden = view !== 'lote'; msg(''); }

  const pdfBlobCache = new Map(); // serverUrl -> blobUrl
  function limparCachePdf() {
    for (const u of pdfBlobCache.values()) URL.revokeObjectURL(u);
    pdfBlobCache.clear();
  }

  function limparFotosPendentes() {
    for (const p of fotosPendentes) if (p.url) URL.revokeObjectURL(p.url);
    fotosPendentes = [];
  }

  let lightboxFotos = [];
  let lightboxIdx = -1;
  let lightboxReqId = 0;

  function anexosDisponiveis() {
    const lista = [];
    for (const a of anexosSalvos) {
      const ehPdf = a.tipo === 'application/pdf';
      lista.push({
        url: `/api/producao/lotes/${Number(lote.id)}/anexos/${Number(a.id)}`,
        nome: a.nomeArquivo || (ehPdf ? 'documento.pdf' : 'foto'),
        ehPdf
      });
    }
    for (const p of fotosPendentes) {
      const ehPdf = p.tipo === 'application/pdf';
      lista.push({url: p.url, nome: p.nome || (ehPdf ? 'documento.pdf' : 'foto'), ehPdf});
    }
    if (!lista.length && legadoTemFoto && lote?.id) {
      const src = $('#foto-preview').getAttribute('src') || `/api/producao/lotes/${Number(lote.id)}/foto`;
      lista.push({url: src, nome: 'Foto da folha', ehPdf: false});
    }
    return lista;
  }

  async function resolverUrlPdf(url) {
    if (url.startsWith('blob:')) return url;
    if (pdfBlobCache.has(url)) return pdfBlobCache.get(url);
    const r = await fetch(url);
    if (!r.ok) throw new Error(`Não foi possível carregar o PDF (${r.status}).`);
    const raw = await r.blob();
    const blob = raw.type === 'application/pdf' ? raw : new Blob([raw], {type: 'application/pdf'});
    const blobUrl = URL.createObjectURL(blob);
    pdfBlobCache.set(url, blobUrl);
    return blobUrl;
  }

  async function atualizarLightbox() {
    const lb = $('#foto-lightbox');
    const item = lightboxFotos[lightboxIdx];
    if (!item) { fecharLightbox(); return; }
    const reqId = ++lightboxReqId;
    const img = $('#foto-lightbox-img');
    const pdfWrap = $('#foto-lightbox-pdf-wrap');
    const btnZoom = $('#foto-lightbox-zoom');
    const btnAbrir = $('#foto-lightbox-abrir');
    const contador = lightboxFotos.length > 1 ? ` (${lightboxIdx + 1}/${lightboxFotos.length})` : '';
    $('#foto-lightbox-titulo').textContent = item.nome + contador;
    lb.classList.remove('zoom');
    btnZoom.textContent = 'Ampliar';
    $('#foto-lightbox-prev').hidden = lightboxFotos.length <= 1;
    $('#foto-lightbox-next').hidden = lightboxFotos.length <= 1;

    if (item.ehPdf) {
      img.hidden = true;
      img.removeAttribute('src');
      btnZoom.hidden = true;
      btnAbrir.href = item.url;
      btnAbrir.hidden = false;
      pdfWrap.innerHTML = '';
      pdfWrap.hidden = false;
      try {
        const pdfUrl = await resolverUrlPdf(item.url);
        if (reqId !== lightboxReqId || lb.hidden) return;
        const iframe = document.createElement('iframe');
        iframe.className = 'prod-lightbox-pdf';
        iframe.title = item.nome || 'Visualização do PDF';
        iframe.src = pdfUrl;
        pdfWrap.replaceChildren(iframe);
      } catch (err) {
        if (reqId !== lightboxReqId || lb.hidden) return;
        msg(err.message || 'Não foi possível abrir o PDF no visualizador.', true);
      }
    } else {
      pdfWrap.hidden = true;
      pdfWrap.innerHTML = '';
      btnAbrir.hidden = true;
      btnAbrir.removeAttribute('href');
      btnZoom.hidden = false;
      img.hidden = false;
      img.src = item.url;
      img.alt = item.nome;
    }
  }

  function abrirLightbox(url) {
    lightboxFotos = anexosDisponiveis();
    if (!lightboxFotos.length && url) lightboxFotos = [{url, nome: 'Foto da folha', ehPdf: false}];
    lightboxIdx = Math.max(0, lightboxFotos.findIndex(f => f.url === url));
    $('#foto-lightbox').hidden = false;
    document.body.style.overflow = 'hidden';
    atualizarLightbox();
    $('#foto-lightbox-fechar').focus();
  }

  function fecharLightbox() {
    const lb = $('#foto-lightbox');
    if (!lb || lb.hidden) return;
    lightboxReqId++;
    lb.hidden = true;
    lb.classList.remove('zoom');
    const img = $('#foto-lightbox-img');
    img.removeAttribute('src');
    img.hidden = false;
    const pdfWrap = $('#foto-lightbox-pdf-wrap');
    pdfWrap.innerHTML = '';
    pdfWrap.hidden = true;
    document.body.style.overflow = '';
    lightboxIdx = -1;
  }

  function alternarZoomLightbox() {
    if (lightboxFotos[lightboxIdx]?.ehPdf) return;
    const lb = $('#foto-lightbox');
    const ativo = lb.classList.toggle('zoom');
    $('#foto-lightbox-zoom').textContent = ativo ? 'Ajustar à tela' : 'Ampliar';
  }

  function navegarLightbox(delta) {
    if (lightboxFotos.length <= 1) return;
    lightboxIdx = (lightboxIdx + delta + lightboxFotos.length) % lightboxFotos.length;
    atualizarLightbox();
  }

  function renderGaleria() {
    const gal = $('#anexos-galeria');
    const img = $('#foto-preview');
    const bloqueado = lote?.status === 'ENVIADO';
    const itensGal = [];

    for (const a of anexosSalvos) {
      const url = `/api/producao/lotes/${Number(lote.id)}/anexos/${Number(a.id)}`;
      const ehPdf = a.tipo === 'application/pdf';
      const nome = a.nomeArquivo || (ehPdf ? 'documento.pdf' : 'foto');
      itensGal.push(`<div class="prod-anexo-card" data-anexo-salvo="${Number(a.id)}">` +
        (ehPdf
          ? `<button type="button" class="prod-anexo-pdf" data-ver-anexo data-url="${url}" title="Clique para visualizar PDF">PDF</button>`
          : `<img src="${url}" alt="${esc(nome)}" data-ver-anexo data-url="${url}" title="Clique para ampliar">`) +
        `<span class="prod-anexo-nome" title="${esc(nome)}">${esc(nome)}</span>` +
        (bloqueado ? '' : `<button type="button" class="prod-anexo-remover" data-rem-salvo="${Number(a.id)}" title="Remover anexo" aria-label="Remover anexo">×</button>`) +
        `</div>`);
    }
    fotosPendentes.forEach((p, idx) => {
      const ehPdf = p.tipo === 'application/pdf';
      itensGal.push(`<div class="prod-anexo-card" data-anexo-pend="${idx}">` +
        (ehPdf
          ? `<button type="button" class="prod-anexo-pdf" data-ver-anexo data-url="${p.url}" title="Clique para visualizar PDF">PDF</button>`
          : `<img src="${p.url}" alt="${esc(p.nome)}" data-ver-anexo data-url="${p.url}" title="Clique para ampliar">`) +
        `<span class="prod-anexo-nome" title="${esc(p.nome)}">${esc(p.nome)}</span>` +
        (bloqueado ? '' : `<button type="button" class="prod-anexo-remover" data-rem-pend="${idx}" title="Remover anexo" aria-label="Remover anexo">×</button>`) +
        `</div>`);
    });

    if (itensGal.length) {
      gal.innerHTML = itensGal.join('');
      gal.hidden = false;
      img.hidden = true;
      img.removeAttribute('src');
    } else {
      gal.innerHTML = '';
      gal.hidden = true;
      if (legadoTemFoto && lote?.id) {
        if (img.hidden || !img.getAttribute('src')) {
          img.src = `/api/producao/lotes/${Number(lote.id)}/foto?t=${Date.now()}`;
          img.hidden = false;
        }
      } else {
        img.hidden = true;
        img.removeAttribute('src');
      }
    }
  }

  async function abrir(id) {
    fecharLightbox();
    const f = $('#cabecalho');
    f.reset(); limparFotosPendentes(); limparCachePdf(); anexosSalvos = []; legadoTemFoto = false; sessaoOcr = null;
    $('#foto').value = ''; $('#aviso-dup').hidden = true; $('#ocr-aviso').textContent = '';
    exibirFaltas = false; mostrarProblemas([]);
    selMedicos.clear(); selExames.clear();
    const img = $('#foto-preview'); img.hidden = true; img.removeAttribute('src');
    if (id) {
      const [l, anexos] = await Promise.all([
        api('/api/producao/lotes/' + id),
        api('/api/producao/lotes/' + id + '/anexos').catch(() => [])
      ]);
      lote = {id: l.id, versao: l.versao, status: l.status};
      for (const k of ['hospitalId', 'dataProducao', 'periodo', 'auxiliar', 'observacao']) f.elements[k].value = l[k] ?? '';
      dataPadraoAtual = f.elements.dataProducao.value || '';
      l.medicoIds.forEach(m => selMedicos.add(m));
      l.exameIds.forEach(e => selExames.add(e));
      itens = l.itens.map(it => ({...it, dataRealizacao: it.dataRealizacao || dataPadraoAtual}));
      anexosSalvos = Array.isArray(anexos) ? anexos : [];
      legadoTemFoto = !!l.temFoto && anexosSalvos.length === 0;
    } else {
      lote = null; itens = [];
      f.elements.dataProducao.value = hojeLocal();
      dataPadraoAtual = f.elements.dataProducao.value;
    }
    renderMedicos(); renderExames();
    mostrar('lote');
    sujo = false;
    revelado = false;
    aplicarMascara();
    await oferecerRascunho(id);
    atualizarEstado();
    await verificarDuplicidades();
    $('#rapido input').focus();
  }

  // ---------- alteracoes nao salvas e rascunho automatico (neste navegador) ----------
  let sujo = false;
  let timerRascunho = null;
  const chaveRascunho = id => `faturamed-rascunho-folha-${id || 'nova'}`;
  function marcarSujo() {
    if (lote?.status === 'ENVIADO') return;
    sujo = true;
    clearTimeout(timerRascunho);
    timerRascunho = setTimeout(guardarRascunho, 800);
  }
  function guardarRascunho() {
    if (!sujo) return;
    const f = $('#cabecalho').elements;
    const itensLimpos = itens.map(({_ocrOrig, ...resto}) => ({...resto, dataRealizacao: resto.dataRealizacao || c.dataProducao || null}));
    const dados = {quando: Date.now(), versao: lote?.versao ?? 0, itens: itensLimpos, medicos: [...selMedicos], exames: [...selExames],
      cabecalho: Object.fromEntries(['hospitalId', 'dataProducao', 'periodo', 'auxiliar', 'observacao'].map(k => [k, f[k].value]))};
    // rascunho fica so nesta aba (sessionStorage): some ao fechar o navegador e ao sair do sistema
    try { sessionStorage.setItem(chaveRascunho(lote?.id), JSON.stringify(dados)); } catch (_) {}
  }
  function descartarRascunho(id) { try { sessionStorage.removeItem(chaveRascunho(id)); localStorage.removeItem(chaveRascunho(id)); } catch (_) {} }
  async function oferecerRascunho(id) {
    let r = null;
    try { r = JSON.parse(sessionStorage.getItem(chaveRascunho(id))); localStorage.removeItem(chaveRascunho(id)); } catch (_) {}
    if (!r || !Array.isArray(r.itens)) return;
    if (id && r.versao !== lote?.versao) { descartarRascunho(id); return; } // a folha mudou no servidor depois do rascunho
    const quando = new Date(r.quando).toLocaleString('pt-BR', {day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit'});
    const restaurar = await fmUi.confirmar({titulo: 'Recuperar alterações não salvas?',
      texto: `Encontramos um rascunho deste lote de ${quando}, com ${r.itens.length} etiqueta(s), que não foi salvo.`,
      confirmar: 'Recuperar rascunho', cancelar: 'Descartar'});
    if (!restaurar) { descartarRascunho(id); return; }
    const f = $('#cabecalho').elements;
    for (const [k, v] of Object.entries(r.cabecalho || {})) if (f[k]) f[k].value = v;
    dataPadraoAtual = f.dataProducao.value || '';
    selMedicos.clear(); (r.medicos || []).forEach(m => selMedicos.add(m));
    selExames.clear(); (r.exames || []).forEach(e => selExames.add(e));
    itens = r.itens.map(it => ({...it, dataRealizacao: it.dataRealizacao || dataPadraoAtual}));
    renderMedicos(); renderExames();
    sujo = true;
    msg('Rascunho recuperado. Confira e salve o lote.');
  }
  async function podeSair() {
    if (!sujo) return true;
    const sair = await fmUi.confirmar({titulo: 'Sair sem salvar?', texto: 'Este lote tem alterações não salvas. Um rascunho fica guardado neste navegador e será oferecido quando você abrir o lote de novo.',
      confirmar: 'Sair sem salvar', cancelar: 'Continuar editando'});
    if (sair) { guardarRascunho(); sujo = false; }
    return sair;
  }
  window.addEventListener('beforeunload', e => { if (sujo) { guardarRascunho(); e.preventDefault(); e.returnValue = ''; } });

  async function carregarHistorico() {
    const caixa = $('#historico');
    caixa.hidden = !lote;
    if (!lote) return;
    const [r, a] = await Promise.all([fetch(`/api/producao/historico/lote/${lote.id}`, {cache: 'no-store'}),
      fetch(`/api/producao/acessos/lote/${lote.id}`, {cache: 'no-store'})]);
    const acessos = a.ok ? await a.json() : [];
    const ACAO = {ABRIU_LOTE: 'Abriu o lote', VIU_FOTO: 'Viu a foto da folha', REVELOU_DADOS: 'Exibiu dados sensíveis'};
    $('#historico-lista').innerHTML = fmUi.linhaDoTempo(r.ok ? await r.json() : [])
      + `<h4 class="fm-acessos-titulo">Quem acessou os dados deste lote</h4>`
      + fmUi.linhaDoTempo(acessos.slice(0, 30).map(x => ({acao: 'ACESSO', descricao: (ACAO[x.acao] || x.acao) + (x.detalhe ? ` · ${x.detalhe}` : ''), usuario: x.usuario, quando: x.quando})));
  }

  // dados sensiveis (carteirinha, guia, senha) mascarados; mostrar fica registrado
  let revelado = false;
  function aplicarMascara() {
    $('.prod-tabela').classList.toggle('fm-sensivel-oculto', !revelado);
    $('#btn-revelar').textContent = revelado ? 'Ocultar dados sensíveis' : 'Mostrar dados sensíveis';
  }

  function atualizarEstado() {
    carregarHistorico().catch(() => {});
    carregarValores();
    const st = lote?.status || 'RASCUNHO';
    $('#lote-status').innerHTML = lote ? fmUi.status(STATUS[st], COR_STATUS[st]) : fmUi.status('Novo (não salvo)', 'cinza');
    const bloqueado = st === 'ENVIADO';
    document.querySelectorAll('#cabecalho input, #cabecalho select, #cabecalho button, #rapido input, #rapido button, #foto, #btn-salvar').forEach(e => e.disabled = bloqueado);
    $('#btn-conferir').hidden = !lote || st !== 'RASCUNHO';
    $('#btn-enviar').hidden = true; // o envio acontece pelo Fechamento e envio
    $('#btn-reabrir').hidden = !lote || st === 'RASCUNHO';
    $('#btn-excluir').hidden = !lote || bloqueado;
    $('#box-data-bloco').hidden = bloqueado;
    renderGaleria();
    renderItens();
  }

  function opcoesVinculo(ids, nome, atual) {
    const lista = [...ids];
    if (atual && !ids.has(atual)) lista.push(atual);
    return `<option value="">${lista.length ? '—' : 'Selecione no topo'}</option>` +
      lista.map(id => `<option value="${id}" ${id === atual ? 'selected' : ''}>${esc(nome(id))}</option>`).join('');
  }

  function renderItens() {
    const bloqueado = lote?.status === 'ENVIADO';
    // com um único médico/exame selecionado, as etiquetas assumem esse valor
    const medUnico = selMedicos.size === 1 ? [...selMedicos][0] : null;
    const exUnico = selExames.size === 1 ? [...selExames][0] : null;
    const dataPadrao = $('#cabecalho').elements.dataProducao.value || '';
    for (const it of itens) {
      if (medUnico && !it.medicoId) it.medicoId = medUnico;
      if (exUnico && !it.exameId) it.exameId = exUnico;
      if (it.medicoId && !selMedicos.has(it.medicoId)) it.medicoId = medUnico;
      if (it.exameId && !selExames.has(it.exameId)) it.exameId = exUnico;
      if (!it.dataRealizacao && dataPadrao) it.dataRealizacao = dataPadrao;
    }
    const vistos = new Map();
    const dis = bloqueado ? 'disabled' : '';
    const faltas = new Map(exibirFaltas ? problemas().map(x => [x.i, new Set(x.p.map(p => p.campo))]) : []);
    const falta = (i, c) => faltas.get(i)?.has(c) ? ' class="prod-falta"' : '';
    $('#itens').innerHTML = itens.map((it, i) => {
      const n = (vistos.get(it.nrAtendimento) || 0) + 1; vistos.set(it.nrAtendimento, n);
      const semVinculo = !it.medicoId || (selExames.size && !it.exameId);
      const classes = [it.pendenteRevisao ? 'pendente' : '', duplicados.has(it.nrAtendimento) ? 'duplicado' : '', n > 1 ? 'repetido' : '', semVinculo ? 'sem-vinculo' : ''].join(' ');
      const dup = duplicados.get(it.nrAtendimento);
      const dupTexto = dup ? 'Já lançado em: ' + dup.map(d => d.txt).join('; ') : '';
      const dupLotes = dup ? [...new Set(dup.map(d => '#' + d.loteId))] : [];
      const dupBadge = dup ? `<span class="prod-dup-badge" title="${esc(dupTexto)}">⚠ ${esc(dupLotes.length > 2 ? `${dupLotes.slice(0, 2).join(', ')} +${dupLotes.length - 2}` : dupLotes.join(', '))}</span>` : '';
      return `<tr class="${classes}" data-i="${i}" title="${esc(dupTexto)}"><td>${i + 1}${n > 1 ? `<small class="prod-rep" title="Atendimento repetido neste lote: ${n}ª etiqueta">${n}ª</small>` : ''}</td>
        <td${falta(i, 'nrAtendimento')}><div class="prod-atend-cel"><input data-campo="nrAtendimento" value="${esc(it.nrAtendimento)}" ${dis}>${dupBadge}</div></td>
        <td${falta(i, 'dataRealizacao')}><input type="date" data-campo="dataRealizacao" value="${esc(it.dataRealizacao)}" ${dis}></td>
        <td${falta(i, 'medicoId')}><select data-vinculo="medicoId" ${dis}>${opcoesVinculo(selMedicos, nomeMedico, it.medicoId)}</select></td>
        <td${falta(i, 'exameId')}><select data-vinculo="exameId" ${dis}>${opcoesVinculo(selExames, nomeExame, it.exameId)}</select></td>
        <td>1</td><td title="${it.id ? 'Prévia pelas regras do hospital' : 'Salve o lote para calcular'}">${moeda(it.id ? valores[it.id] : null)}</td>
        ${CAMPOS.filter(c => c !== 'nrAtendimento').map(c => `<td${falta(i, c)}><input data-campo="${c}" value="${esc(it[c])}" ${dis}${SENSIVEIS.has(c) ? ' class="fm-sensivel" autocomplete="off"' : ''}></td>`).join('')}
        <td>${bloqueado ? '' : `${it.pendenteRevisao ? `<button type="button" class="text-button" data-ok title="Marcar como conferida com a foto" aria-label="Marcar como conferida">${fmUi.icone('ok')}</button>` : ''}<button type="button" class="text-button prod-perigo" data-remover title="Remover etiqueta" aria-label="Remover etiqueta">${fmUi.icone('fechar')}</button>`}</td></tr>`;
    }).join('') || fmUi.vazio(19, {titulo: 'Nenhuma etiqueta neste lote', texto: 'Leia a foto da folha ou digite o nº de atendimento no campo acima.'});
    const pend = itens.filter(i => i.pendenteRevisao).length;
    const datas = [...new Set(itens.map(i => i.dataRealizacao).filter(Boolean))].sort();
    const resumoDatas = datas.length > 1 ? ` · ${datas.length} datas (${fmtData(datas[0])} a ${fmtData(datas[datas.length - 1])})` : '';
    $('#contagem').textContent = `${itens.length} etiqueta(s) em ${vistos.size} atendimento(s)${resumoDatas}${pend ? ` · ${pend} pendente(s)` : ''}`;
    if (exibirFaltas) mostrarProblemas(problemas());
  }

  async function verificarDuplicidades() {
    duplicados = new Map();
    const lotesDup = new Set();
    const atend = [...new Set(itens.map(i => i.nrAtendimento).filter(Boolean))];
    if (atend.length) {
      const lista = await api('/api/producao/duplicidades', json('POST', {atendimentos: atend, loteId: lote?.id}));
      for (const d of lista) {
        const txt = `lote #${d.loteId} de ${fmtData(d.dataProducao)} (${d.hospital})`;
        lotesDup.add(`lote #${d.loteId}`);
        duplicados.set(d.nrAtendimento, [...(duplicados.get(d.nrAtendimento) || []), {loteId: d.loteId, txt}]);
      }
    }
    const aviso = $('#aviso-dup');
    aviso.hidden = !duplicados.size;
    const listaLotes = [...lotesDup].slice(0, 6).join(', ') + (lotesDup.size > 6 ? ` e mais ${lotesDup.size - 6}` : '');
    aviso.textContent = duplicados.size ? `⚠ Possível cobrança em dobro: ${duplicados.size} atendimento(s) já constam em outro lote (${listaLotes}).` : '';
    renderItens();
  }

  function novoItem(nr, origem) {
    return {id: null, nrAtendimento: nr, dataHoraAtendimento: '', paciente: '', prontuario: '', dataNascimento: '', filiacao: '', convenio: '', convenioCodigo: '', plano: '',
      carteirinha: '', guia: '', senha: '', nrPrescricao: '', procedimento: '', medicoSolicitante: '', origem, pendenteRevisao: true, medicoId: null, exameId: null,
      dataRealizacao: $('#cabecalho').elements.dataProducao.value || ''};
  }

  async function adicionarRapido(e) {
    e.preventDefault();
    const campo = e.target.elements.nr;
    const nr = campo.value.replace(/\s/g, '');
    if (!nr) return;
    const existente = itens.find(i => i.nrAtendimento === nr);
    const item = novoItem(nr, 'MANUAL');
    if (existente) for (const k of Object.keys(item)) if (!['id', 'origem', 'pendenteRevisao', 'exameId'].includes(k)) item[k] = existente[k];
    itens.push(item);
    campo.value = '';
    const qtd = itens.filter(i => i.nrAtendimento === nr).length;
    msg(qtd > 1 ? `Atendimento ${nr}: ${qtd}ª etiqueta adicionada (dados copiados da anterior; escolha o exame).` : `Atendimento ${nr} adicionado. Complete os dados na tabela.`);
    await verificarDuplicidades();
    campo.focus();
  }

  // tenta casar o texto lido (procedimento / tipo de agenda) com um exame selecionado
  function sugerirExame(texto) {
    const t = sem(texto);
    if (!t) return null;
    const achado = exames.find(e => selExames.has(e.id) && (t.includes(sem(e.nome)) || sem(e.nome).includes(t)));
    return achado ? achado.id : null;
  }

  const FRASES_OCR = [
    'Estou tentando ler estas etiquetas…',
    'Decifrando essas etiquetas…',
    'Acho que a impressora estava com o toner fraco nesse dia. Mas vai dar certo!',
    'Caraca… colaram tudo torto! Vamos lá!',
    'A enfermeira estava inspirada nesse dia, hein!',
    'Nossa… esse paciente eu acho que já vi por aqui!',
    'Passando a lupa no código de barras… calma que ele sai!',
    'Conferindo se o número do atendimento não está tímido hoje…',
    'Quem dobrou a folha bem em cima do nome do convênio? Brincadeira, já achei!',
    'Ajeitando os óculos para ler a etiqueta lá do cantinho…',
    'Respirando fundo e encarando essa pilha de etiquetas…',
    'Esse plantão rendeu, hein? Quase terminando de ler!',
    'Desvendando a arte moderna dessas etiquetas coladas na folha…',
    'Separando atendimento por atendimento com carinho…',
    'Se a impressora colaborou, o faturamento agradece!',
    'Calma que o café ainda está quente — já já termino!',
    'Checando se não escapou nenhum dígito da carteirinha…',
    'Fazendo mágica para transformar foto de papel em tabela certinha…',
    'Alinhando as etiquetas mentalmente… quase lá!',
    'Lendo mais rápido que letra de receita médica… prometo!'
  ];

  function embaralhar(lista) {
    const copia = lista.slice();
    for (let i = copia.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1));
      [copia[i], copia[j]] = [copia[j], copia[i]];
    }
    return copia;
  }

  function iniciarCarregamentoOcr(progressoInicial) {
    let fila = embaralhar(FRASES_OCR);
    let pos = 0;
    const fecharCubo = window.fmTatil?.carregando(fila[0]);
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
      pos++;
      if (pos >= fila.length) {
        const ultima = fila[fila.length - 1];
        fila = embaralhar(FRASES_OCR);
        if (fila[0] === ultima && fila.length > 1) [fila[0], fila[1]] = [fila[1], fila[0]];
        pos = 0;
      }
      const proxima = fila[pos];
      fraseEl.classList.add('trocando');
      timerTroca = setTimeout(() => {
        fraseEl.textContent = proxima;
        fraseEl.classList.remove('trocando');
      }, 320);
    }, 5000);
    return {
      progresso(txt) { if (progEl) progEl.textContent = txt || ''; },
      fechar() {
        clearInterval(intervalo);
        clearTimeout(timerTroca);
        fecharCubo?.();
      }
    };
  }

  async function lerFoto(e) {
    const arquivos = Array.from(e.target.files || []);
    if (!arquivos.length) return;
    for (const arquivo of arquivos) {
      const tipo = arquivo.type || (arquivo.name?.toLowerCase().endsWith('.pdf') ? 'application/pdf' : 'image/jpeg');
      const fonte = tipo === 'application/pdf' && arquivo.type !== 'application/pdf'
        ? new Blob([arquivo], {type: 'application/pdf'})
        : arquivo;
      const url = URL.createObjectURL(fonte);
      fotosPendentes.push({file: arquivo, url, nome: arquivo.name || 'anexo', tipo});
    }
    renderGaleria();

    const rotulo = $('#btn-foto');
    rotulo.classList.add('carregando');
    rotulo.querySelector('.fm-ico')?.replaceWith(Object.assign(document.createElement('span'), {className: 'fm-spinner'}));
    $('#foto').disabled = true;

    const hospitalId = $('#cabecalho').elements.hospitalId.value;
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
            preencherCabecalho(r.cabecalho);
            const lidos = Array.isArray(r.itens) ? r.itens : [];
            const dataPadraoLote = $('#cabecalho').elements.dataProducao.value || '';
            for (const it of lidos) {
              it.exameId = sugerirExame(it.procedimento) || sugerirExame(r.cabecalho?.tipoAgenda);
              if (!it.dataRealizacao && dataPadraoLote) it.dataRealizacao = dataPadraoLote;
              it._ocrOrig = Object.fromEntries(CAMPOS_DIF.map(c => [c, String(it[c] || '').trim()]));
            }
            itens.push(...lidos);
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
        marcarSujo();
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
        $('#ocr-aviso').textContent = `${totalLidas} etiqueta(s) lida(s)${arquivos.length > 1 ? ` em ${arquivos.length} arquivo(s)` : ''}${sufixo}.${erros.length ? ' Erros: ' + erros.join('; ') : ' Confira antes de salvar.'}`;
        if (erros.length) msg(erros[0], true);
      }
      await verificarDuplicidades();
    } finally {
      rotulo.classList.remove('carregando');
      rotulo.querySelector('.fm-spinner')?.insertAdjacentHTML('afterend', fmUi.icone('camera'));
      rotulo.querySelector('.fm-spinner')?.remove();
      rotulo.querySelector('span').textContent = 'Ler fotos ou PDF';
      $('#foto').disabled = false;
      $('#foto').value = '';
    }
  }

  function preencherCabecalho(c) {
    if (!c) return;
    const f = $('#cabecalho').elements;
    if (c.auxiliar && !f.auxiliar.value) f.auxiliar.value = c.auxiliar;
    const p = sem(c.periodo).toUpperCase();
    for (const k of Object.keys(PERIODOS)) if (p.startsWith(k.slice(0, 4))) f.periodo.value = k;
    if (c.medico) {
      const alvo = sem(c.medico);
      const m = medicos.find(x => sem(x.nome).includes(alvo));
      if (m) selMedicos.add(m.id);
    }
    if (c.tipoAgenda) {
      const alvo = sem(c.tipoAgenda);
      const ex = exames.find(x => alvo.includes(sem(x.nome)) || sem(x.nome).includes(alvo));
      if (ex) selExames.add(ex.id);
    }
    renderMedicos(); renderExames();
  }

  async function enviarFeedbackOcr(loteId, hospitalId, itensSnapshot) {
    if (!sessaoOcr || !sessaoOcr.etiquetasLidas) return;
    const snapshot = sessaoOcr;
    sessaoOcr = null;
    let semAjuste = 0, camposCorrigidos = 0;
    const correcoes = [];
    for (const it of itensSnapshot) {
      if (!it._ocrOrig) continue;
      let mudouItem = false;
      for (const c of CAMPOS_DIF) {
        const antes = it._ocrOrig[c] || '';
        const depois = String(it[c] || '').trim();
        if (antes !== depois) { mudouItem = true; camposCorrigidos++; }
      }
      if (!mudouItem) semAjuste++;
      // Apenas campos estruturais (zero PII de paciente) vao para o dicionario aprendido
      for (const [prop, campo] of CAMPOS_APRENDIZADO) {
        const antes = it._ocrOrig[prop] || '';
        const depois = String(it[prop] || '').trim();
        if (antes && depois && antes !== depois) {
          correcoes.push({campo, origem: antes, correto: depois});
        }
      }
    }
    try {
      await api('/api/producao/ocr/feedback', json('POST', {
        loteId,
        hospitalId: hospitalId || null,
        motor: snapshot.motor || '',
        etiquetasLidas: snapshot.etiquetasLidas,
        etiquetasFinais: itensSnapshot.length,
        etiquetasSemAjuste: semAjuste,
        camposCorrigidos,
        barcodesLidos: snapshot.barcodesLidos,
        correcoesAutomaticas: snapshot.correcoesAutomaticas,
        tempoMs: snapshot.tempoMs,
        correcoes
      }));
    } catch (_) { /* telemetria/aprendizado e best-effort e nunca bloqueia o salvamento */ }
  }

  async function salvar() {
    const f = $('#cabecalho');
    if (!f.reportValidity()) return null;
    if (!selMedicos.size) { msg('Selecione ao menos um médico executante.', true); return null; }
    const semNr = itens.findIndex(i => !i.nrAtendimento);
    if (semNr >= 0) { msg(`Etiqueta ${semNr + 1} está sem nº de atendimento.`, true); return null; }
    const c = Object.fromEntries(new FormData(f));
    const itensSnapshot = itens.slice();
    const itensLimpos = itens.map(({_ocrOrig, ...resto}) => ({...resto, dataRealizacao: resto.dataRealizacao || c.dataProducao || null}));
    const corpo = {cabecalho: {...c, hospitalId: +c.hospitalId, medicoIds: [...selMedicos], exameIds: [...selExames], versao: lote?.versao ?? 0}, itens: itensLimpos};
    const l = await api(lote ? `/api/producao/lotes/${lote.id}` : '/api/producao/lotes', json(lote ? 'PUT' : 'POST', corpo));
    lote = {id: l.id, versao: l.versao, status: l.status};
    if (fotosPendentes.length) {
      const novos = [];
      for (const p of fotosPendentes) {
        const fd = new FormData(); fd.append('arquivo', p.file);
        const salvo = await api(`/api/producao/lotes/${l.id}/anexos`, {method: 'POST', body: fd});
        if (salvo) novos.push(salvo);
      }
      anexosSalvos.push(...novos);
      limparFotosPendentes();
      legadoTemFoto = false;
    }
    enviarFeedbackOcr(l.id, +c.hospitalId, itensSnapshot);
    itens = l.itens;
    atualizarEstado();
    descartarRascunho(null);
    descartarRascunho(l.id);
    sujo = false;
    msg('Lote salvo.');
    window.fmEfeitos?.pulso($('#lote-status'));
    return l;
  }

  // lista, por etiqueta, o que impede a conferência do lote
  function problemas() {
    const lista = [];
    itens.forEach((it, i) => {
      const p = [];
      if (!/^\d{7,10}$/.test(it.nrAtendimento || '')) p.push({campo: 'nrAtendimento', txt: it.nrAtendimento ? `atendimento "${it.nrAtendimento}" inválido` : 'sem nº de atendimento'});
      if (!(it.dataRealizacao || '').trim()) p.push({campo: 'dataRealizacao', txt: 'sem data do exame'});
      if (!(it.paciente || '').trim()) p.push({campo: 'paciente', txt: 'sem paciente'});
      if (!it.medicoId) p.push({campo: 'medicoId', txt: 'sem médico'});
      if (selExames.size && !it.exameId) p.push({campo: 'exameId', txt: 'sem exame'});
      if (it.pendenteRevisao) p.push({campo: null, txt: 'não conferida com a foto (use o botão de conferir na linha)'});
      if (p.length) lista.push({i, p});
    });
    return lista;
  }

  function mostrarProblemas(lista) {
    const box = $('#problemas');
    if (!lista.length) { box.hidden = true; box.innerHTML = ''; return; }
    const soRevisao = lista.every(x => x.p.length === 1 && !x.p[0].campo);
    box.innerHTML = `<strong>Não é possível conferir: ${lista.length} etiqueta(s) com problema</strong>
      ${soRevisao ? `<button type="button" class="secondary-button" data-revisar-todas>${fmUi.icone('ok')} Já conferi todas com a foto</button>` : ''}
      <ul>${lista.map(x => `<li><a href="#" data-ir="${x.i}">Linha ${x.i + 1}${itens[x.i].paciente ? ` (${esc(itens[x.i].paciente)})` : ''}</a>: ${x.p.map(p => esc(p.txt)).join(', ')}</li>`).join('')}</ul>`;
    box.hidden = false;
  }

  async function mudarStatus(status) {
    if (status !== 'RASCUNHO') {
      const lista = problemas();
      exibirFaltas = true;
      renderItens();
      mostrarProblemas(lista);
      if (lista.length) { msg(''); $('#problemas').scrollIntoView({behavior: 'smooth', block: 'center'}); return; }
    }
    if (lote.status === 'RASCUNHO' && !(await salvar())) return;
    const l = await api(`/api/producao/lotes/${lote.id}/status`, json('POST', {status}));
    lote = {id: l.id, versao: l.versao, status: l.status};
    atualizarEstado();
    msg(`Lote ${STATUS[status].toLowerCase()}.`);
    window.fmEfeitos?.pulso($('#lote-status'));
  }

  // colunas opcionais da tabela de etiquetas (lembradas neste navegador)
  function configurarColunas() {
    // padrão: só os campos enviados ao hospital (data do exame, atendimento, médico, exame, qtd, valor, nome)
    const OPCIONAIS = [[8, 'Data/hora'], [10, 'Nascimento'], [11, 'Prontuário'], [12, 'Convênio'], [13, 'Plano'], [14, 'Carteirinha'], [15, 'Guia'], [16, 'Senha'], [17, 'Procedimento'], [18, 'Solicitante']];
    const SENS_COLS = [14, 15, 16];
    const chave = 'faturamed-producao-colunas-ocultas-v3';
    const padrao = OPCIONAIS.map(([n]) => n);
    let ocultas;
    try { ocultas = new Set(JSON.parse(localStorage.getItem(chave)) ?? padrao); } catch (_) { ocultas = new Set(padrao); }
    const estilo = document.createElement('style');
    document.head.append(estilo);
    const aplicar = () => {
      estilo.textContent = [...ocultas].map(n => `.prod-tabela :is(th, td):nth-child(${n}) { display: none; }`).join('\n');
      try { localStorage.setItem(chave, JSON.stringify([...ocultas])); } catch (_) {}
      $('#btn-revelar').hidden = SENS_COLS.every(n => ocultas.has(n));
    };
    $('#colunas').innerHTML = OPCIONAIS.map(([n, nome]) => `<label><input type="checkbox" value="${n}" ${ocultas.has(n) ? '' : 'checked'}>${nome}</label>`).join('');
    $('#colunas').addEventListener('change', e => { const n = +e.target.value; e.target.checked ? ocultas.delete(n) : ocultas.add(n); aplicar(); });
    aplicar();
  }

  // ---------- envio de varios lotes de uma vez ----------
  let lotesAtuais = [];
  const selecionados = new Set();
  function atualizarSelecao() {
    const escolhidos = lotesAtuais.filter(l => selecionados.has(l.id));
    const hospitais = new Set(escolhidos.map(l => l.hospitalId));
    const etiquetas = escolhidos.reduce((t, l) => t + l.itens, 0);
    $('#barra-envio').hidden = !escolhidos.length;
    $('#sel-resumo').innerHTML = escolhidos.length
      ? `<b>${escolhidos.length}</b> lote(s) · ${etiquetas} etiqueta(s)${hospitais.size > 1 ? ' · <span class="pl-aviso">hospitais diferentes: envie um hospital por vez</span>' : ` · ${esc(escolhidos[0].hospital)}`}`
      : '';
    $('#btn-enviar-sel').disabled = hospitais.size !== 1;
    const conferidos = lotesAtuais.filter(l => l.status === 'CONFERIDO');
    $('#sel-todos').checked = conferidos.length > 0 && conferidos.every(l => selecionados.has(l.id));
    $('#sel-todos').indeterminate = escolhidos.length > 0 && !$('#sel-todos').checked;
    document.querySelectorAll('#lotes tr[data-id]').forEach(tr => tr.classList.toggle('pl-marcado', selecionados.has(+tr.dataset.id)));
  }

  const proteger = fn => async (...a) => { try { await fn(...a); } catch (e) { msg(e.message, true); } };

  ligarMulti($('#sel-medicos'), selMedicos, renderMedicos);
  ligarMulti($('#sel-exames'), selExames, renderExames);
  $('#btn-novo-exame').addEventListener('click', proteger(adicionarExame));
  $('#novo-exame').addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); proteger(adicionarExame)(); } });
  $('#filtros').addEventListener('submit', proteger(async e => { e.preventDefault(); await listar(); }));
  $('#lotes').addEventListener('click', proteger(async e => {
    if (e.target.closest('.pl-sel, .pl-planilha')) return; // selecionar ou baixar planilha nao abre o lote
    const tr = e.target.closest('tr[data-id]'); if (tr) await abrir(+tr.dataset.id);
  }));
  $('#btn-novo').addEventListener('click', proteger(() => abrir(null)));
  $('#btn-voltar').addEventListener('click', proteger(async () => { if (!(await podeSair())) return; mostrar('lista'); await listar(); }));
  // qualquer edicao na folha marca alteracao nao salva
  ['input', 'change', 'submit'].forEach(ev => $('#view-lote').addEventListener(ev, e => {
    if (e.target.closest('#colunas, #box-data-bloco, [data-busca], #novo-exame')) return;
    marcarSujo();
  }));
  // alterar a data padrão do cabeçalho atualiza apenas etiquetas que ainda seguiam a data padrão anterior
  $('#cabecalho').elements.dataProducao.addEventListener('change', e => {
    const nova = e.target.value || '';
    for (const it of itens) {
      if (nova) {
        if (!it.dataRealizacao || it.dataRealizacao === dataPadraoAtual) it.dataRealizacao = nova;
      } else if (dataPadraoAtual && it.dataRealizacao === dataPadraoAtual) {
        it.dataRealizacao = '';
      }
    }
    dataPadraoAtual = nova;
    renderItens();
  });
  $('#box-data-bloco').addEventListener('toggle', e => {
    if (!e.target.open) return;
    $('#bloco-de').max = Math.max(1, itens.length);
    $('#bloco-ate').max = Math.max(1, itens.length);
    if (!$('#bloco-de').value || +$('#bloco-de').value > itens.length) $('#bloco-de').value = 1;
    $('#bloco-ate').value = Math.max(1, itens.length);
    if (!$('#bloco-data').value) $('#bloco-data').value = $('#cabecalho').elements.dataProducao.value || '';
  });
  function aplicarDataBloco(de, ate, data) {
    if (!itens.length) { msg('Nenhuma etiqueta na tabela para alterar.', true); return; }
    if (!data) { msg('Escolha a data do exame.', true); return; }
    const ini = Math.max(1, Math.min(itens.length, de));
    const fim = Math.max(1, Math.min(itens.length, ate));
    if (ini > fim) { msg('A linha inicial deve ser menor ou igual à linha final.', true); return; }
    for (let i = ini - 1; i < fim; i++) itens[i].dataRealizacao = data;
    marcarSujo();
    renderItens();
    $('#box-data-bloco').open = false;
    msg(ini === 1 && fim === itens.length
      ? `Data ${fmtData(data)} aplicada a todas as ${itens.length} etiqueta(s).`
      : `Data ${fmtData(data)} aplicada às linhas ${ini} a ${fim}.`);
  }
  $('#btn-bloco-aplicar').addEventListener('click', () => aplicarDataBloco(+$('#bloco-de').value, +$('#bloco-ate').value, $('#bloco-data').value));
  $('#btn-bloco-todas').addEventListener('click', () => aplicarDataBloco(1, itens.length, $('#bloco-data').value));
  $('#view-lote').addEventListener('click', e => { if (e.target.closest('[data-remover], [data-ok], [data-revisar-todas]')) marcarSujo(); });
  $('#rapido').addEventListener('submit', proteger(adicionarRapido));
  $('#foto').addEventListener('change', proteger(lerFoto));
  $('#foto-preview').addEventListener('click', e => abrirLightbox(e.target.getAttribute('src')));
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
  $('#anexos-galeria').addEventListener('click', proteger(async e => {
    const ver = e.target.closest('[data-ver-anexo]');
    if (ver) {
      abrirLightbox(ver.dataset.url || ver.getAttribute('src'));
      return;
    }
    const remPend = e.target.closest('[data-rem-pend]');
    if (remPend) {
      const idx = +remPend.dataset.remPend;
      const removido = fotosPendentes.splice(idx, 1)[0];
      if (removido?.url) URL.revokeObjectURL(removido.url);
      renderGaleria();
      return;
    }
    const remSalvo = e.target.closest('[data-rem-salvo]');
    if (remSalvo && lote?.id) {
      const anexoId = +remSalvo.dataset.remSalvo;
      if (!(await fmUi.confirmar({titulo: 'Remover anexo?', texto: 'O arquivo será excluído deste lote.', confirmar: 'Remover', perigo: true}))) return;
      await api(`/api/producao/lotes/${lote.id}/anexos/${anexoId}`, {method: 'DELETE'});
      const urlAnexo = `/api/producao/lotes/${Number(lote.id)}/anexos/${anexoId}`;
      if (pdfBlobCache.has(urlAnexo)) { URL.revokeObjectURL(pdfBlobCache.get(urlAnexo)); pdfBlobCache.delete(urlAnexo); }
      anexosSalvos = anexosSalvos.filter(a => a.id !== anexoId);
      renderGaleria();
      msg('Anexo removido.');
    }
  }));
  $('#itens').addEventListener('input', e => {
    const tr = e.target.closest('tr[data-i]'); if (!tr || !e.target.dataset.campo) return;
    itens[+tr.dataset.i][e.target.dataset.campo] = e.target.value;
  });
  $('#itens').addEventListener('change', proteger(async e => {
    const tr = e.target.closest('tr[data-i]'); if (!tr) return;
    if (e.target.dataset.vinculo) { itens[+tr.dataset.i][e.target.dataset.vinculo] = e.target.value ? +e.target.value : null; renderItens(); }
    else if (e.target.dataset.campo === 'nrAtendimento') await verificarDuplicidades();
    else if (e.target.dataset.campo === 'dataRealizacao') renderItens();
  }));
  $('#itens').addEventListener('click', proteger(async e => {
    const tr = e.target.closest('tr[data-i]'); if (!tr) return;
    const i = +tr.dataset.i;
    if (e.target.matches('[data-remover]')) { itens.splice(i, 1); await verificarDuplicidades(); }
    else if (e.target.matches('[data-ok]')) { itens[i].pendenteRevisao = false; renderItens(); }
  }));
  $('#problemas').addEventListener('click', e => {
    const ir = e.target.closest('[data-ir]');
    if (ir) {
      e.preventDefault();
      const tr = document.querySelector(`#itens tr[data-i="${ir.dataset.ir}"]`);
      tr?.scrollIntoView({behavior: 'smooth', block: 'center'});
      (tr?.querySelector('.prod-falta input, .prod-falta select') || tr?.querySelector('input'))?.focus();
    } else if (e.target.matches('[data-revisar-todas]')) {
      itens.forEach(it => { it.pendenteRevisao = false; });
      renderItens();
      msg('Todas as etiquetas foram marcadas como conferidas. Clique em "Marcar como conferido" novamente.');
    }
  });
  $('#btn-salvar').addEventListener('click', proteger(async () => { await salvar(); await verificarDuplicidades(); }));
  $('#btn-conferir').addEventListener('click', proteger(() => mudarStatus('CONFERIDO')));
  $('#btn-enviar').addEventListener('click', proteger(() => mudarStatus('ENVIADO')));
  $('#btn-reabrir').addEventListener('click', proteger(() => mudarStatus('RASCUNHO')));
  $('#btn-excluir').addEventListener('click', proteger(async () => {
    if (!(await fmUi.confirmar({titulo: 'Excluir este lote?', texto: 'O lote e todas as etiquetas lançadas nele serão apagados. Não é possível desfazer.', confirmar: 'Excluir lote', perigo: true}))) return;
    await api(`/api/producao/lotes/${lote.id}`, {method: 'DELETE'});
    mostrar('lista'); await listar();
  }));

  $('#cards').addEventListener('click', proteger(async e => {
    const c = e.target.closest('[data-status]'); if (!c) return;
    $('#filtros').elements.status.value = c.dataset.status;
    await listar();
  }));
  $('#cards').addEventListener('keydown', e => { if ((e.key === 'Enter' || e.key === ' ') && e.target.dataset.status) { e.preventDefault(); e.target.click(); } });
  $('#lotes').addEventListener('click', proteger(async e => { if (e.target.closest('[data-novo-lote]')) await abrir(null); }));
  $('#lotes').addEventListener('keydown', e => { if (e.key === 'Enter' && e.target.matches('tr[data-id]')) e.target.click(); });
  configurarColunas();
  $('#lotes').addEventListener('change', e => {
    const c = e.target.closest('[data-sel]'); if (!c) return;
    c.checked ? selecionados.add(+c.dataset.sel) : selecionados.delete(+c.dataset.sel);
    atualizarSelecao();
  });
  $('#sel-todos').addEventListener('change', e => {
    lotesAtuais.filter(l => l.status === 'CONFERIDO').forEach(l => e.target.checked ? selecionados.add(l.id) : selecionados.delete(l.id));
    document.querySelectorAll('#lotes [data-sel]').forEach(c => { c.checked = selecionados.has(+c.dataset.sel); });
    atualizarSelecao();
  });
  $('#btn-limpar-sel').addEventListener('click', () => {
    selecionados.clear();
    document.querySelectorAll('#lotes [data-sel]').forEach(c => { c.checked = false; });
    atualizarSelecao();
  });
  $('#btn-enviar-sel').addEventListener('click', proteger(async () => {
    const escolhidos = lotesAtuais.filter(l => selecionados.has(l.id));
    const etiquetas = escolhidos.reduce((t, l) => t + l.itens, 0);
    const ok = await fmUi.confirmar({titulo: `Enviar ${escolhidos.length} lote(s) ao hospital?`,
      texto: `Será gerado um fechamento com ${etiquetas} etiqueta(s) para ${escolhidos[0].hospital}. Os lotes ficam bloqueados para edição e o hospital é avisado por e-mail.`,
      confirmar: 'Gerar fechamento e enviar'});
    if (!ok) return;
    const fecharCubo = window.fmTatil?.carregando('Gerando o fechamento…');
    let d;
    try { d = await api('/api/producao/fechamentos/por-lotes', json('POST', {loteIds: escolhidos.map(l => l.id)})); } finally { fecharCubo?.(); }
    msg(`Fechamento nº ${d.fechamento.id} gerado com ${escolhidos.length} lote(s), total ${Number(d.fechamento.total).toLocaleString('pt-BR', {style: 'currency', currency: 'BRL'})}.`);
    window.fmTatil?.confete();
    await listar();
  }));
  $('#btn-revelar').addEventListener('click', proteger(async () => {
    if (!revelado && lote) await api('/api/producao/acessos/revelar', json('POST', {entidade: 'LOTE', id: lote.id}));
    revelado = !revelado;
    aplicarMascara();
    if (revelado) carregarHistorico().catch(() => {});
  }));
  $('#btn-foco').addEventListener('click', () => window.fmEfeitos?.foco());

  proteger(async () => {
    await carregarCadastros();
    const ocr = await api('/api/producao/ocr/status');
    const params = new URLSearchParams(location.search);
    for (const k of ['status', 'hospitalId', 'medicoId', 'exameId']) if (/^[A-Z0-9_]{1,20}$/.test(params.get(k) || '')) $('#filtros').elements[k].value = params.get(k);
    if (['status', 'hospitalId', 'medicoId', 'exameId'].some(k => params.get(k))) await listar();
    const folha = params.get('folha');
    if (folha) await abrir(+folha);
    if (!ocr.disponivel) $('#ocr-aviso').textContent = 'Leitura automática desligada no servidor (nenhum motor OCR disponível). Lance as etiquetas manualmente.';
    await listar();
  })();
})();
