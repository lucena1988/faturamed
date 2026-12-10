-- Permite registrar a data real de realizacao do exame por etiqueta/atendimento
-- (quando um unico lote/arquivo reune exames realizados em datas diferentes).
-- Quando nula, assume a data_producao do cabecalho do lote.
alter table producao_item add column data_realizacao date;
create index idx_producao_item_data_realizacao on producao_item(data_realizacao) where data_realizacao is not null;
