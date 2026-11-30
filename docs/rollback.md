# Rollback de deploy

O workflow [.github/workflows/rollback.yml](../.github/workflows/rollback.yml) volta um
ambiente para um commit anterior. Ele **nao e automatico**: voce escolhe o ambiente e o commit,
e ele refaz o deploy desse commit no Railway (`railway up`), como o [Deploy](deploy-railway.md)
normal. Depois consulta `APP_URL/api/health` por ate 5 minutos.

## Quando usar

- O Deploy terminou com falha no health check (o resumo da execucao avisa e aponta para este fluxo).
- O deploy passou, mas a versao nova tem um problema serio em producao ou homologacao.

## Passo a passo

1. **Descubra o commit bom.** Em **Actions > Deploy**, abra o ultimo deploy verde *antes* do problema.
   No resumo da execucao, copie o campo **Commit**. Precisa ser o SHA completo (40 caracteres).
   Uma tag tambem funciona.
2. Va em **Actions > Rollback > Run workflow**.
3. Preencha:
   - **ambiente**: `homologacao` ou `producao`
   - **ref**: o SHA completo (ou a tag)
4. Clique em **Run workflow**.
5. Em **producao**, a execucao fica aguardando a aprovacao no environment `producao`
   (a mesma do Deploy). Aprove em **Review deployments**.
6. Acompanhe a execucao. Ao terminar, o resumo mostra o commit restaurado e a URL.
   Confirme abrindo o sistema.

## O que o rollback faz e o que nao faz

| Faz | Nao faz |
|---|---|
| Reconstroi a imagem do commit informado e publica no Railway | Nao reaproveita a imagem antiga: demora o mesmo que um deploy normal |
| Confere `/api/health` apos publicar | **Nao desfaz migracoes do banco (Flyway)** |
| Usa a mesma aprovacao de producao do Deploy | Nao impede o proximo deploy: um novo merge na `main` sobrescreve o rollback |

### Cuidado com o banco

Se o commit ruim aplicou uma migracao, voltar o codigo nao a desfaz. O codigo antigo precisa
funcionar com o esquema novo. Por isso, em mudancas de banco, prefira migracoes que **so adicionam**
(colunas e tabelas novas) e deixe remocoes e renomeacoes para um deploy posterior, depois que a
versao nova estiver estavel. Se uma migracao ja quebrou o banco, restaure o backup (ver [backup-r2.md](backup-r2.md)).

### Depois do rollback

- Evite novos merges na `main` ate corrigir o problema; o proximo deploy volta a publicar o codigo atual.
- Corrija na `develop`, passe pela CI e faca o deploy normal.

## Alternativa mais rapida: Redeploy no Railway

No painel do Railway, abra o servico, **Deployments**, escolha um deploy anterior e use **Redeploy**.
Costuma ser mais rapido por nao passar pelo GitHub, mas nao deixa registro nem exige a aprovacao de
producao. Prefira o workflow quando quiser rastreabilidade.

## Teste antes de precisar

O fluxo so foi validado depois de rodar uma vez. Teste em **homologacao**, com um SHA recente que voce
sabe que esta bom: assim voce descobre problemas de secret, variavel ou permissao sem pressa.

## Requisitos

Os mesmos do Deploy: secret `RAILWAY_TOKEN` e variaveis `RAILWAY_SERVICE` e `APP_URL` em cada
environment (`homologacao` e `producao`). Veja [deploy-railway.md](deploy-railway.md).
