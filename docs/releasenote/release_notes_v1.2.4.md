# SonderChess v1.2.4 (Turbo)

- **Analyse ultra-rapide façon Chess.com (~2× encore plus rapide)** :
  - Pool persistant de workers Stockfish 17.1 préchauffés au démarrage (`StockfishPool`, 0 ms de démarrage à froid).
  - Parallélisation jusqu'à 7 workers 1-thread avec ordonnancement dynamique *work-stealing* en micro-blocs inversés LPT.
  - Arrêt anticipé sur positions décidées (`|cp| ≥ 1100` ou mat dès profondeur 6), livre d'ouvertures express, coups forcés à 0 ms, déduplication des transpositions et `MultiPV = 2` sélectif (100 % de parité de labels Chess.com).
  - Nouveau preset par défaut **Instant** (`d10 / 12k nœuds`) · **Fast** (`d14 / 65k`) · **Deep** (`d18 / 200k`).
- **Nouveaux sons de pièces en bois sec** (`snd_default_*.ogg`) + préchargement au démarrage et 8 streams audio simultanés.
