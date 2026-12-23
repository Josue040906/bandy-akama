-- Les rôles à qui un outil est proposé (par exemple SPERS_CHEF), séparés par
-- des virgules ; vide pour tous. Le rôle de l'utilisateur vient de son
-- contexte (champ « role ») ; l'API RH reste seule juge de ses droits.
ALTER TABLE bandy_tool
    ADD COLUMN IF NOT EXISTS roles VARCHAR(200);
