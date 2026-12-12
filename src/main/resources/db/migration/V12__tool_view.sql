-- La vue d'un outil de lecture : la route de l'application qui montre le même
-- résultat, avec les mêmes filtres (par exemple /documents?statut={statut}).
-- Bandy en tire un bouton sous la réponse, ou ouvre la page quand l'utilisateur
-- le demande ; les arguments de l'appel remplissent la route.
ALTER TABLE bandy_tool ADD COLUMN IF NOT EXISTS view_route VARCHAR(500);
