-- Aprendizado continuo local de OCR (sem dados pessoais de pacientes - LGPD),
-- metricas de precisao e suporte a multiplos anexos (fotos/PDF) por lote.

create table ocr_correcao_aprendida (
    id bigserial primary key,
    hospital_id bigint references hospital_cadastro(id) on delete cascade,
    campo varchar(30) not null check (campo in ('CONVENIO', 'CONVENIO_CODIGO', 'PLANO', 'PROCEDIMENTO', 'MEDICO_SOLICITANTE')),
    chave_origem varchar(200) not null,
    valor_correto varchar(200) not null,
    ocorrencias int not null default 1,
    atualizado_em timestamp not null default now()
);
create unique index uk_ocr_correcao_hospital_campo_origem
    on ocr_correcao_aprendida (coalesce(hospital_id, 0), campo, chave_origem);
create index idx_ocr_correcao_hospital_campo
    on ocr_correcao_aprendida (hospital_id, campo);

create table ocr_metrica_lote (
    id bigserial primary key,
    lote_id bigint references producao_lote(id) on delete cascade,
    hospital_id bigint references hospital_cadastro(id) on delete set null,
    motor varchar(30) not null default 'rapidocr',
    etiquetas_lidas int not null default 0,
    etiquetas_finais int not null default 0,
    etiquetas_sem_ajuste int not null default 0,
    campos_corrigidos int not null default 0,
    barcodes_lidos int not null default 0,
    correcoes_automaticas int not null default 0,
    tempo_ms int not null default 0,
    criado_em timestamp not null default now()
);
create index idx_ocr_metrica_hospital on ocr_metrica_lote (hospital_id, criado_em desc);

create table producao_lote_anexo (
    id bigserial primary key,
    lote_id bigint not null references producao_lote(id) on delete cascade,
    ordem int not null default 0,
    nome_arquivo varchar(200) not null default '',
    arquivo bytea not null,
    tipo varchar(80) not null,
    criado_em timestamp not null default now()
);
create index idx_producao_lote_anexo_lote on producao_lote_anexo (lote_id, ordem, id);
