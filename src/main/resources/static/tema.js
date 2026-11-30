(function () {
  const key = 'faturamed-tema';
  let theme = 'light';
  try { theme = localStorage.getItem(key) || 'light'; } catch (_) {}
  const icons = {
    dark: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20.9 13A9 9 0 0 1 11 3.1 9 9 0 1 0 20.9 13Z"/></svg>',
    light: '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5"/></svg>'
  };
  function apply(value) {
    theme = value === 'dark' ? 'dark' : 'light';
    document.documentElement.dataset.theme = theme;
    document.querySelectorAll('[data-theme-toggle]').forEach(button => {
      const next = theme === 'dark' ? 'light' : 'dark';
      button.innerHTML = icons[next];
      button.title = next === 'dark' ? 'Ativar modo escuro' : 'Ativar modo claro';
      button.setAttribute('aria-label', button.title);
      button.setAttribute('aria-pressed', String(theme === 'dark'));
    });
  }
  apply(theme);
  document.addEventListener('DOMContentLoaded', () => {
    const host = document.querySelector('header .session-actions') || document.querySelector('.topbar') || document.querySelector('.access-form');
    if (!host) return;
    const button = document.createElement('button'); button.type = 'button'; button.className = 'theme-toggle'; button.dataset.themeToggle = '';
    host.prepend(button);
    button.addEventListener('click', () => { apply(theme === 'dark' ? 'light' : 'dark'); try { localStorage.setItem(key, theme); } catch (_) {} });
    apply(theme);
  });
  window.addEventListener('storage', event => { if (event.key === key) apply(event.newValue); });
})();

/* Identificacao do ambiente (APP_AMBIENTE, informado em /api/health): HML na homologacao, LOCAL no docker compose.
   Fora de producao desenha uma faixa listrada no topo e um selo no canto, por cima da tela,
   sem alterar as cores do sistema. Em producao (vazio, PRD) nao desenha nada. */
(function () {
  const chave = 'faturamed-ambiente';
  const producao = ['', 'PRD', 'PROD', 'PRODUCAO', 'PRODUCTION'];
  const nomes = { HML: 'Ambiente de Homologação', HOMOLOGACAO: 'Ambiente de Homologação', DEV: 'Ambiente de Desenvolvimento', LOCAL: 'Ambiente Local' };
  // Cor de cada ambiente: HML amarelo, LOCAL azul, DEV lilas; outros codigos usam o amarelo.
  const css = `
    .ambiente-faixa,.ambiente-selo{--ambiente-cor:#f59e0b}
    html[data-ambiente="local"] .ambiente-faixa,html[data-ambiente="local"] .ambiente-selo{--ambiente-cor:#38bdf8}
    html[data-ambiente="dev"] .ambiente-faixa,html[data-ambiente="dev"] .ambiente-selo{--ambiente-cor:#a78bfa}
    .ambiente-faixa{position:fixed;top:0;left:0;right:0;height:5px;z-index:2147483646;pointer-events:none;
      background:repeating-linear-gradient(-45deg,var(--ambiente-cor) 0 12px,#1f2937 12px 24px)}
    .ambiente-selo{position:fixed;left:12px;bottom:12px;z-index:2147483646;pointer-events:none;
      padding:4px 12px;border-radius:999px;background:var(--ambiente-cor);color:#1f2937;box-shadow:0 2px 8px rgba(0,0,0,.25);
      font:700 12px/1.4 system-ui,-apple-system,"Segoe UI",sans-serif;letter-spacing:.06em;text-transform:uppercase}
    @media print{.ambiente-faixa,.ambiente-selo{display:none}}`;

  function quandoPronto(fn) {
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', fn, { once: true });
    else fn();
  }

  function mostrar(valor) {
    const codigo = String(valor || '').trim().toUpperCase();
    if (producao.includes(codigo) || document.querySelector('.ambiente-selo')) return;
    const nome = nomes[codigo] || 'Ambiente ' + codigo;
    document.documentElement.dataset.ambiente = codigo.toLowerCase();
    if (!document.title.startsWith('[' + codigo + ']')) document.title = '[' + codigo + '] ' + document.title;
    const estilo = document.createElement('style');
    estilo.textContent = css;
    const faixa = document.createElement('div');
    faixa.className = 'ambiente-faixa';
    faixa.setAttribute('aria-hidden', 'true');
    const selo = document.createElement('div');
    selo.className = 'ambiente-selo';
    selo.setAttribute('role', 'note');
    selo.textContent = nome;
    document.head.append(estilo);
    document.body.append(faixa, selo);
  }

  let salvo = null;
  try { salvo = sessionStorage.getItem(chave); } catch (_) {}
  if (salvo !== null) { quandoPronto(() => mostrar(salvo)); return; }
  fetch('/api/health', { credentials: 'same-origin', headers: { Accept: 'application/json' } })
    .then(resposta => resposta.ok ? resposta.json() : null)
    .then(dados => {
      if (!dados) return;
      const ambiente = String(dados.ambiente || '');
      try { sessionStorage.setItem(chave, ambiente); } catch (_) {}
      quandoPronto(() => mostrar(ambiente));
    })
    .catch(() => {});
})();
