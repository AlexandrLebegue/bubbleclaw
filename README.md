# BubbleClaw

Bulle de chat flottante pour Android, connectée à **ton propre gateway OpenClaw**
(API HTTP compatible OpenAI). Un homard un peu trop mignon vit par-dessus toutes
tes applications : tu le touches, il photographie l'écran, ouvre le chat avec le
contexte de ce que tu regardais, puis discute avec ton agent.

> BubbleClaw est un client personnel pour un gateway auto-hébergé. Il n'y a pas
> de serveur BubbleClaw, pas de compte, pas de télémétrie. Tout part uniquement
> vers l'URL que tu configures, y compris les rapports de crash si tu laisses
> l'option activée.

## Ce que ça fait

- **Bulle persistante** (`BubbleService`) en service de premier plan, taille
  configurable de 32 à 72 dp (48 dp par défaut), draggable, qui se colle au bord
  le plus proche et mémorise sa position verticale et son côté (gauche/droite),
  y compris après rotation. Si elle était active au redémarrage, `BootReceiver`
  la relance après un reboot.
- **Skins de bulle** : homard (défaut), trombone façon Clippy, panda et chien.
  Le choix se fait dans les réglages avec un aperçu animé de chaque skin et
  s'applique immédiatement à la bulle flottante.
- **Capture d'écran sans popup MediaProjection** via l'API Accessibility
  (`takeScreenshot`, Android 11+), image réduite à 1080 px de large, JPEG q70,
  plus une vignette 320 px.
- **Contexte automatique** : nom de l'application au premier plan, URL de la page
  quand l'app est un navigateur connu, titre de fenêtre sinon, texte visible en
  option. La carte de contexte est une seule ligne compacte : icône de l'app,
  nom, page et vignette 36 dp. Toute la ligne ouvre la capture en plein écran.
- **Chat en verre (0.23)** : même famille visuelle que le mode vocal. Voile en
  dégradé, panneau givré légèrement transparent, aurore de vagues derrière le
  panneau (lueur calme au repos, ondulation pendant la réflexion, pulsation au
  rythme du texte reçu, vagues qui suivent la voix pendant la dictée), bulles
  utilisateur en dégradé chaud, bulles de réponse en verre. Le bouton rond du
  composeur change de rôle : micro quand le champ est vide (**dictée** :
  transcription Speaches insérée et envoyée, réponse normale et complète),
  envoi quand il y a du texte, stop pendant une réponse. Dans l'en-tête, un
  bouton vagues bascule vers la conversation vocale.
- **Panneau de discussion flottant** : la fenêtre de chat est translucide avec
  un léger voile sombre (`#66000000`) pour détacher la discussion de l'app
  derrière ; seule la carte du panneau est opaque (`#FF1B1518`, largeur 92 %
  plafonnée à 420 dp, hauteur maximale 80 % de la zone utile, coins arrondis
  24 dp, bordure corail, ombre). Marge de 16 dp sur les côtés. À l'ouverture, la bulle se déplace en haut au centre ; le panneau est
  toujours ancré en bas de l'écran (0.27) pour que le champ de saisie reste
  sous le pouce, puis juste au-dessus du clavier. Un tap hors du panneau le ferme.
- **Ouverture immédiate** : le panneau s'affiche au tap avec un squelette
  « Capture de l'écran… » et un shimmer, puis la carte se remplit quand la
  capture est prête, sans relancer l'activité. Le décodage, le redimensionnement
  et la compression JPEG tournent sur un executor dédié, jamais sur le thread
  principal.
- **Rendu markdown** : gras, italique, code inline, blocs de code, titres,
  listes à puces et numérotées, liens cliquables corail et séparateurs. Les
  messages de l'assistant sont rendus en `Spannable` par un parser et un
  renderer maison, tolérants au markdown partiel du streaming ; les messages
  utilisateur restent en texte simple. Les liens `[libellé](url)`, les URLs
  nues et les autolinks `<https://…>` / `www.…` sont cliquables et colorés en
  corail. Les tableaux GFM (`| col | col |` + ligne `|---|`) sont détectés et
  rendus en grille dessinée avec cellules, en-tête et séparateurs.
- **Animation d'ouverture** : la bulle s'enfonce (0.86, 90 ms) et glisse en haut
  au centre du téléphone (220 ms) ; le voile apparaît en fondu, le panneau monte
  depuis le bas (56 dp, 0.94 → 1.0, 340 ms, courbe « emphasized », rendu sur
  calque matériel) et ses sections suivent en cascade (35 ms d'écart). Les
  nouveaux messages s'ajoutent sans reconstruire le fil et glissent en place
  (fondu + 14 dp, 280 ms), avec un défilement doux. À chaque tap, le homard
  plisse les yeux et lève ses pinces pendant 460 ms. La fermeture redescend le
  panneau en 180 ms puis la bulle retrouve sa position. Retour haptique léger.
- **Second tap sur la bulle** : si la discussion est déjà ouverte, le même tap
  joue l'animation inverse et ferme le panneau, sans nouvelle capture ni
  réouverture, même si une capture est encore en cours (elle est annulée). L'état
  est tenu par `BubbleService`, renseigné par `ChatActivity` à la création et
  libéré à la destruction (rotation, retour arrière, fermeture par tap
  extérieur), donc une activité morte ne bloque jamais la bulle.
- **Travail de fond synchronisé** : le moteur de conversation (`ChatViewModel`)
  vit au niveau du process, pas de l'activité. Fermer le panneau ne coupe plus
  la requête en cours : la réponse continue, se persiste dans la bonne
  conversation et la bulle passe en `AnswerReady` ; la notification du service
  affiche « Réponse prête ». À la réouverture, le fil et le streaming en cours
  sont déjà là. Les écritures capturent conversation + messages sous le même
  verrou, donc changer de fil ne perd plus la dernière sauvegarde.
- **Chat en streaming SSE** vers `chat/completions`, avec `x-openclaw-model`
  pour sélectionner le modèle backend du gateway, et repli automatique en
  non-streaming, messages d'erreur en français et bouton « Réessayer ». Pendant
  une réponse, le bouton d'envoi devient « Annuler la réponse » : il coupe la
  connexion en cours, efface le texte partiel et rend la main immédiatement.
- **Copie et lisibilité** : un appui long sur une bulle de message copie son
  contenu. Les messages utilisateur utilisent un texte sombre sur le corail
  pour rester lisibles (contraste renforcé).
- **Diagnostic sans adb** : un écran `Diagnostic` dans les réglages affiche la
  dernière trace de crash (horodatage + texte brut sélectionnable), la version
  de l'app, le modèle Android, l'état de l'accessibilité et de l'overlay, l'URL
  et le modèle configurés (jamais le jeton), et les 20 dernières lignes du
  journal interne. Des boutons copient ou partagent la trace et le journal.
- **Journal interne borné** : `Diag.log(...)` écrit dans `filesDir/diag.log`,
  plafonné à 200 Ko, les événements clés (démarrage, tap sur la bulle, capture,
  ouverture/fermeture du panneau, changements d'état, erreurs réseau). Aucun
  contenu de conversation n'y est enregistré.
- **Rapports de crash consentis** : `CrashReporter` écrit toujours la trace en
  local et, si le réglage `Envoyer les rapports de crash` est actif (par
  défaut), la POSTe vers `{gateway}/chat/completions` avec `user: android:crash`
  sur un thread limité à 2,5 s. La trace ne part que vers l'URL configurée.
- **Conversations multiples** : chaque fil est enregistré dans
  `filesDir/conversations/<id>.json` (écriture atomique), avec son titre, sa
  date et son identifiant de session. **Bandeau de conversations (0.26)** : sous
  l'en-tête, les 12 conversations les plus récentes sont des pastilles (🎙 pour
  celles passées en vocal, l'active en corail) : un tap bascule, un appui long
  propose Renommer / Supprimer, « Toutes › » ouvre la liste complète. Le
  bandeau se replie pendant la saisie. La liste complète (aussi via le titre de
  l'en-tête) montre titre, aperçu du dernier message, date relative (« il y a
  5 min », « hier 18:40 »), un menu ⋮ Renommer / Supprimer, et une recherche
  (insensible aux accents) dès plus de 5 conversations. Une conversation
  ouverte mais jamais utilisée disparaît quand on la quitte. Le bouton `+`
  lance une nouvelle conversation ; supprimer la conversation active bascule
  automatiquement sur la plus récente, ou en crée une vide s'il n'en reste plus.
- **Session par conversation** : chaque conversation garde son propre champ
  `user` côté gateway, donc deux fils ne se mélangent pas. Le bouton
  « Effacer la conversation » réinitialise le fil actif et sa session.
  Les captures jointes sont copiées dans `cacheDir/conversation/<id>` et
  référencées par chemin, jamais en base64 dans le JSON.
- **Historique envoyé au gateway** : tout le fil utile (hors erreurs) dans
  l'ordre, plafonné aux 40 derniers messages. Le premier message de la session
  porte l'en-tête de contexte et, selon le réglage, l'image ; les suivants
  n'envoient que le texte. Une icône appareil-photo dans la barre permet de
  rattacher une nouvelle capture au message suivant.
- **Composeur compact** : à gauche de la saisie, une icône image active ou
  coupe l'envoi de la capture au gateway (`Non` par défaut, la capture reste
  locale pour la vignette) ; un trombone ouvre le sélecteur de fichier et joint
  une image au prochain message. Les deux boutons ont un état visuel corail.
- **Sessions stables** : chaque conversation réutilise son identifiant de
  session d'un lancement à l'autre, donc elle continue côté gateway.
- **Animation de réflexion** : bulle dédiée avec le homard en humeur Thinking,
  trois points qui rebondissent en décalé (boucle 900 ms, décalage 150 ms) et
  légère pulsation. Elle disparaît dès le premier morceau de texte reçu ; aucun
  texte « … » ou « Réflexion… » n'est affiché.
- **Mode contrôle** (désactivé par défaut) : l'agent peut appeler des outils
  locaux (`tap`, `swipe`, `scroll`, `type_text`, `press_key`, `open_app`,
  `screenshot`). Les coordonnées sont exprimées dans celles de la capture, puis
  converties en pixels écran. Six allers-retours d'outils maximum par question.
  Quand le mode est off, **aucun** tableau `tools` n'est envoyé au modèle.
- **Appui long = barre de réactions** : façon réactions Facebook, une barre
  s'ouvre au-dessus de la bulle et ses emoji jaillissent un par un avec un
  rebond (🎙️ Parler, 💬 Discussion, 🕹️ Contrôle, ⚙️ Réglages, 🧹 Effacer,
  🙈 Masquer). 🎙️ est présélectionné côté bulle : **relâcher sans bouger lance
  la conversation vocale, qui écoute aussitôt**. Glisser le doigt sur un autre
  emoji le grossit avec son libellé et le choisit au relâchement ; s'éloigner
  de la barre annule. Avec TalkBack, le menu classique reste utilisé.
- **Conversation vocale (0.21)** : appui long sur la bulle (voir ci-dessus),
  raccourci d'app (appui long sur l'icône) ou bouton de l'écran
  principal. Gros bouton micro : **tap pour parler**, tap pour envoyer (la fin
  de parole est aussi détectée automatiquement après un silence réglable,
  2,5 s par défaut, 2 min maximum). États visibles
  Écoute / Réflexion / Réponse, transcription affichée. Le son est enregistré en
  WAV 16 kHz mono (`AudioRecord`), transcrit par **Speaches** en local
  (`/v1/audio/transcriptions`, faster-whisper), envoyé au gateway dans la
  conversation active, puis la réponse streamée est découpée en phrases,
  nettoyée du markdown et lue phrase par phrase (`/v1/audio/speech`, Piper,
  `MediaPlayer`) dès que la première est prête. Un tap pendant la réponse la
  coupe et relance l'écoute ; « Annuler » abandonne l'enregistrement ; fermer
  l'écran coupe micro, requête et lecture. En mode conversation automatique, le
  micro se rouvre après la réponse. Si la synthèse Speaches échoue, la voix
  Android (`TextToSpeech`) prend le relais. Le micro n'est jamais ouvert en
  dehors de cet écran.
- **Interface vocale intégrée** : l'écran vocal est une fenêtre transparente
  posée sur l'app en cours, comme un assistant du système. Un voile en dégradé
  garde le haut de l'écran visible et le bas lisible. En bas, une aurore de
  vagues floutées (`VoiceWaveView`) s'anime : tons chauds corail/orange/rose
  qui suivent le niveau du micro quand tu parles, tons froids violet/bleu/rose
  qui suivent le volume réel de la réponse lue (enveloppe du WAV synchronisée
  sur `MediaPlayer`), lueur ondulante pendant la réflexion. Statut en pastille
  « verre » avec le homard, réponse en grand texte blanc, boutons ronds en
  verre (fermer, micro, réglages), entrée et sortie animées. En bas, la ligne
  « mode · conversation ▾ » ouvre un menu pour reprendre une conversation
  récente ou en commencer une nouvelle sans quitter le vocal.
- **Détection de fin de parole (0.26)** : le niveau de bruit ambiant est
  appris avant que tu parles puis figé (plafonné), et une fois la parole
  détectée un seuil plus bas garde les fins de mots et passages calmes : la
  phrase n'est plus coupée au milieu.
- **Tours vocaux légers** : même session et même fil que le chat (messages
  marqués 🎙), mais **sans** capture, digest, image ni outils ; seuls les 16
  derniers messages texte partent, avec une consigne orale sans markdown dont
  la longueur est réglable : Courtes (1–2 phrases, 250 tokens), Normales
  (3–6 phrases, 700 tokens, défaut) ou Détaillées (1500 tokens).
- **Mascotte dessinée au Canvas** : `LobsterView` (idle qui flotte et cligne des
  yeux, réflexion avec pinces qui tapotent, joie avec yeux `^ ^`) et
  `LobsterBubbleView` (badge circulaire, halo pulsé, pastille verte). Le homard
  interne au badge oscille en continu (3 dp, 3,6 s, rotation 1,5° en opposition
  de phase ; 5 dp et 1,8 s en Thinking). Seule la vue interne bouge, jamais la
  fenêtre overlay : le drag et les taps restent exacts.

## Build

Prérequis : JDK 21 et Android SDK 35. Renseignez `ANDROID_HOME` vers votre
installation du SDK (ou `sdk.dir` dans `local.properties`). Le projet cible
AGP 8.7.3, Kotlin 2.0.21, `compileSdk 35`, `minSdk 30`, JVM 17.

```bash
./gradlew assembleDebug --no-daemon
```

APK généré :

```
app/build/outputs/apk/debug/app-debug.apk
```

Pour garder une copie de livraison :

```bash
mkdir -p dist
cp app/build/outputs/apk/debug/app-debug.apk dist/bubbleclaw-debug.apk
```

Ne pas modifier `gradle.properties` : la mémoire est calibrée pour le build
(`-Xmx1536m`, 2 workers, pas de daemon).

Installation sur un téléphone branché :

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Configuration

Ouvrir l'app → **Réglages** (ou appui long sur la bulle → Réglages).

| Champ | Défaut | Rôle |
|---|---|---|
| URL du gateway | vide | Base HTTP de votre gateway, par exemple `http://adresse-du-gateway:18789/v1`. Avec ou sans `/v1` : BubbleClaw ajoute `/v1` seulement s'il manque. |
| Jeton | vide | Envoyé en `Authorization: Bearer …`. |
| Modèle | `openclaw/boss` | Champ `model` de la requête, inchangé. |
| Modèle backend | `hyperqwen/qwen4-35b-a3b-qengine` | Toujours transmis dans l'en-tête `x-openclaw-model` ; une valeur vide est remplacée par ce défaut. Le champ `model` reste `openclaw/boss`. |
| Session | `android:bubbleclaw` | Champ `user`, stable entre les lancements. |

Bloc **Voix** :

| Champ | Défaut | Rôle |
|---|---|---|
| URL Speaches | `http://192.168.1.59:18030` | Serveur Speaches local (sans authentification), avec ou sans `/v1`. |
| Modèle de transcription | `istupakov/parakeet-tdt-0.6b-v3-onnx` | Champ `model` de `/v1/audio/transcriptions`. |
| Langue | `fr` | Champ `language` de la transcription. |
| Modèle de synthèse vocale | `speaches-ai/piper-fr_FR-upmc-medium` | Champ `model` de `/v1/audio/speech`. |
| Voix | `upmc` | Champ `voice`, réponse en WAV. |
| Lire les réponses à voix haute | on | Off : la réponse s'affiche seulement. |
| Mode conversation automatique | on | Réécoute automatiquement après la réponse. |
| Longueur des réponses vocales | Normales | Courtes, Normales ou Détaillées (consigne + plafond de tokens). |
| Arrêter d'écouter après un silence de | 2,5 s | 1,5 s, 2,5 s, 4 s ou Jamais (tap pour envoyer) ; vaut aussi pour la dictée. |

**Tester la voix** synthétise une phrase puis la retranscrit et affiche les
durées mesurées.

Interrupteurs :

- **Capturer l'écran à chaque ouverture** (off depuis la 0.23) : le chat
  s'ouvre aussitôt avec le nom de l'app et la page ; le bouton 📷 (en-tête ou
  carte de contexte) capture l'écran à la demande, en masquant un instant le
  panneau et la bulle, et la capture part avec le message suivant.
- **Nouvelle conversation après une pause** (10 min) : à l'ouverture du chat
  ou du mode vocal, une nouvelle conversation démarre si la précédente est
  inactive depuis ce délai (choix : à chaque ouverture, 5, 10, 30 min,
  jamais). Les anciennes restent dans le sélecteur ; une « Réponse prête » non
  lue n'est jamais masquée.
- **Envoyer la dictée du chat automatiquement** (on).
- **Inclure le texte visible** (off) : ajoute un digest des textes de la fenêtre
  active au premier message (max 1500 caractères).
- **Mode contrôle** (off) : autorise les outils d'action sur l'écran.
- **Réponses en streaming** (on) : désactivable pour forcer le mode non-stream.
- **Taille de la bulle** (48 dp) : slider de 32 à 72 dp, appliqué immédiatement
  si le service tourne.
- **Skin de la bulle** : homard, trombone, panda ou chien ; aperçu direct et
  application immédiate.
- **Envoyer les rapports de crash** (on) : la trace part uniquement vers l'URL
  du gateway configuré, jamais ailleurs. Désactivé, seul le fichier local
  `filesDir/crash-*.txt` est écrit.

**Tester la connexion** fait un `GET /v1/models` et affiche les modèles trouvés,
ou l'erreur réseau en français.

## Permissions demandées et pourquoi

- **Affichage par-dessus les autres apps** (`SYSTEM_ALERT_WINDOW`) : c'est la
  bulle flottante.
- **Service d'accessibilité** : capture d'écran native, lecture du nom de l'app,
  de l'URL du navigateur, du texte visible, et exécution des gestes en mode
  contrôle. Rien n'est lu en continu : la capture et le digest sont demandés au
  moment où tu touches la bulle ou quand un outil `screenshot` est appelé.
- **Notifications** (Android 13+) : notification du service de premier plan, avec
  une action « Arrêter ».
- **Internet** : uniquement vers le gateway configuré, conversations et rapports
  de crash consentis inclus.
- **Micro** (`RECORD_AUDIO`, demandé au premier tap sur le micro) : uniquement
  dans l'écran de conversation vocale, au premier plan. Refusé définitivement,
  l'écran explique comment l'autoriser et ouvre les paramètres de l'app.
- **RECEIVE_BOOT_COMPLETED** : `BootReceiver` relance la bulle au démarrage du
  téléphone si elle était active et si l'autorisation d'overlay est toujours
  accordée.

L'écran principal et les réglages affichent une checklist **en direct** de ces
autorisations, avec un bouton par ligne. Si le service d'accessibilité est coupé,
le chat s'ouvre quand même et explique ce qui manque au lieu de planter.

## Architecture (décisions techniques)

```
app/src/main/java/dev/bubbleclaw/
  BubbleClawApp.kt        initialisation des préférences
  AppPrefs.kt             SharedPreferences (URL, jeton, modèle, session, options)
  ScreenReaderService.kt  AccessibilityService : capture, app, URL, digest, gestes
  BubbleService.kt        service foreground + overlay WindowManager
  BootReceiver.kt         relance la bulle après un redémarrage
  CrashReporter.kt        trace de crash locale + envoi consenti au gateway
  Diag.kt                 journal interne borné à 200 Ko (sans contenu de chat)
  LobsterBubbleView.kt    badge circulaire animé
  LobsterView.kt          mascotte Canvas (idle / thinking / happy)
  ContextHolder.kt        passage en mémoire entre bulle et chat + snapshot contexte
  ChatActivity.kt         panneau flottant, carte contexte, rendu des messages
  ChatViewModel.kt        moteur process-wide : conversations, réseau, outils
  MarkdownParser.kt       parser markdown pur Kotlin (blocs + inline)
  MarkdownRenderer.kt     conversion du parser en Spannable Android
  ShimmerDrawable.kt      shimmer du squelette de contexte
  ConversationStore.kt    conversations JSON, sessions, images et nettoyage
  ThinkingIndicatorView.kt bulle de réflexion + points animés
  MaxHeightScrollView.kt  plafonne la hauteur du fil dans le panneau
  ApiClient.kt            HttpURLConnection + org.json, SSE et non-stream
  ControlTools.kt         schémas JSON des outils + exécution locale
  Permissions.kt          checklist d'autorisations partagée
  MainActivity.kt         onboarding + accueil
  SettingsActivity.kt     réglages, test gateway, checklist, bulle on/off
  DiagnosticActivity.kt   trace de crash, état app, journal, copier/partager
  ReactionBarView.kt      barre de réactions de l'appui long (Canvas, pop-in en cascade)
  VoiceActivity.kt        écran vocal : machine à états tap → écoute → STT → gateway → TTS
  VoiceRecorder.kt        AudioRecord 16 kHz mono → WAV, fin de parole, durée max
  VoicePlayer.kt          file TTS Speaches → MediaPlayer, repli TextToSpeech, focus audio
  VoiceOrbView.kt         gros bouton micro en verre animé (niveau, réflexion, réponse)
  VoiceWaveView.kt        aurore de vagues façon assistant système (micro / voix de l'IA)
  SpeachesClient.kt       STT multipart + TTS WAV (HttpURLConnection, annulable)
  VoiceMode.kt            historique voix, longueur des réponses, détecteur de silence, WAV
  RelativeTime.kt         dates relatives de la liste des conversations
  VoiceText.kt            nettoyage markdown + découpage en phrases du flux
  SessionPolicy.kt        règle « nouvelle conversation après une pause »
```

Choix assumés :

- **Aucune nouvelle dépendance** : `HttpURLConnection`, `org.json`,
  `Executors`/`Thread`/`Handler`. Les seules libs sont celles du squelette
  (AndroidX core/appcompat/material/constraintlayout/lifecycle).
- **Pas de Compose**, uniquement des Views classiques, layouts XML et vues
  construites à la main pour les bulles de message.
- **Fichier de capture + `ContextHolder`** : l'image est écrite dans
  `cacheDir/captures`, seuls des chemins passent par l'Intent (pas de limite
  Binder), et le `ContextHolder` sert de raccourci en mémoire. Le cache est
  élagué aux 20 captures les plus récentes.
- **Panneau flottant plutôt qu'overlay dans le service** : `ChatActivity`
  utilise une fenêtre plein écran translucide, sans dim système ni fond opaque,
  avec un panneau flottant dessiné dans l'activité. C'est le choix le plus
  stable sur Android 12–16 : l'application courante reste visible autour du
  panneau, l'IME reste géré par la fenêtre de l'activité (`adjustResize` +
  insets IME), la rotation et la sauvegarde d'état sont natives, et le service
  ne garde que la bulle.
- **`ChatViewModel`** est un singleton applicatif (`ChatViewModel.get`) : il
  garde les messages, le streaming et la boucle d'outils même quand le panneau
  est fermé. `ConversationStore` écrit chaque ajout dans un fichier temporaire
  puis le renomme ; l'activité ne fait que s'attacher/détacher et rendre l'état.
- **Images de conversation** : le premier message (ou une reprise de contexte)
  copie la capture dans `cacheDir/conversation/<id>` pour que l'élagage des
  captures ne casse pas l'historique ; le JSON ne contient que le chemin.
- **Effacement** : le menu de la bulle efface la conversation active (et sa
  session), les réglages effacent toutes les conversations ; dans les deux cas
  le cache d'images et le fil en mémoire suivent, et l'activité ouverte se met à
  jour immédiatement.
- **Confidentialité des crashes** : les traces sont d'abord écrites dans
  `filesDir`. L'envoi au gateway est un réglage explicite, actif par défaut,
  limité à l'URL configurée et à un thread court ; le jeton n'apparaît jamais
  dans l'écran de diagnostic. Désactivé, rien ne quitte l'appareil.
- **Mode contrôle strictement conditionnel** : la liste `tools` est construite à
  chaque requête seulement si `controlMode` est vrai **et** que le service
  d'accessibilité est connecté. Sinon la clé `tools` est absente du JSON.
- **Capture des outils** : après `screenshot()`, l'image fraîche est renvoyée
  comme message utilisateur avec `data:image/jpeg;base64,…`, ce qui permet au
  modèle de relire l'écran sans dépendre d'un format de tool-result exotique.
- **Menu de la bulle** : `PopupMenu` ancré sur la vue overlay ; en cas d'échec du
  token de fenêtre, un message explique que le menu est momentanément
  indisponible plutôt que de planter.

## Utilisation

1. Accorder l'overlay, le service d'accessibilité et les notifications.
2. Renseigner l'URL du gateway et le jeton, puis **Tester la connexion**.
3. **Démarrer la bulle**. Le homard apparaît, se déplace et se colle aux bords.
4. Toucher le homard : ouverture du chat avec le contexte (app, page) ; 📷 pour
   joindre une capture, micro pour dicter.
5. Appui long puis relâcher : conversation vocale, le micro s'ouvre directement.
   Appui long en glissant vers un emoji : discussion, mode contrôle, réglages,
   effacer la conversation, masquer.
6. Dans le chat, la pastille verte et le homard joyeux signalent une réponse
   arrivée.

## Vérifié au build / à tester sur un vrai téléphone

Vérifié ici : compilation `assembleDebug` verte après chaque point, test JVM
`testDebugUnitTest` vert (markdown : gras, code inline, bloc de code, listes,
markdown partiel), ressources et manifeste liés, APK produit. La version 0.7
ajoute l'écran de diagnostic, le journal borné et l'envoi de crash consenti.
Le panneau suit les insets IME, les conversations sont relues depuis
`filesDir/conversations/`, les
animations sont démarrées/arrêtées avec le cycle de vie, et le chat vide affiche
un accueil court (une phrase + le homard) au lieu d'un écran blanc.

À valider sur appareil (nécessite un gateway et un téléphone réels) :

- capture réelle via le service d'accessibilité sur différentes apps ;
- extraction de l'URL sur Chrome, Firefox, Brave, Edge, Samsung Internet, Opera,
  DuckDuckGo, Vivaldi, Chromium ;
- position de la bulle après rotation et redémarrage ;
- affichage du menu long-press au-dessus d'autres apps ;
- streaming SSE réel, gestion des tool calls et des six itérations ;
- exécution des gestes et du texte dans des champs variés ;
- comportement des insets sur Android 12 à 16 (panneau, IME, scrim, tap extérieur) ;
- persistance réelle du fil après fermeture, rotation et redémarrage ;
- animation de réflexion et disparition au premier chunk SSE ;
- déplacement de la bulle en haut au centre, réaction yeux plissés/pinces levées,
  fermeture au second tap même pendant une capture ;
- oscillation du homard dans la bulle et pause écran éteint ;
- autorisation notifications sur Android 13/14/15/16 ;
- ouverture du panneau et démarrage du service au boot sur Android 16 ;
- réception réelle d'un rapport de crash par le gateway et lecture de l'écran
  de diagnostic sans adb ;
- fluidité perçue de l'ouverture (< 150 ms) et du déploiement depuis la bulle ;
- rendu markdown réel pendant un flux SSE et ouverture des liens.

## Notes

Code original écrit pour ce dépôt. Le projet PokeClaw (Apache-2.0) a servi de
référence de patterns Accessibility/overlay ; aucun code d'Andee (licence
custom) n'a été utilisé.
