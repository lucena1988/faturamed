-- Gerar, revisar e atualizar relatorios procuram repeticoes por anterior_id; sem indice, cada busca lia a base inteira.
create index visita_base_anterior on visita_base_hospitalar(anterior_id) where anterior_id is not null;
