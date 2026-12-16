<h1 align="center">Noam's Morphe Patches (Fork)</h1>

<p align="center">
  <a href="https://github.com/loui771w/Chess-Morphe-Patches/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/loui771w/Chess-Morphe-Patches?label=release"></a>
  <img alt="Morphe patches" src="https://img.shields.io/badge/Morphe-patches-3DDC84?logo=android&logoColor=white">
  <a href="LICENSE"><img alt="GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-lightgrey"></a>
</p>

<p align="center">
  <a href="https://www.buymeacoffee.com/Noamm"><img alt="Buy Me A Coffee" src="https://www.buymeacoffee.com/assets/img/custom_images/orange_img.png"></a>
</p>

This is a modified patch of Noam's, which focuses on chess.com only.


## [Open this link to add this repo to Morphe](https://morphe.software/add-source?github=loui771w/Chess-Morphe-Patches&name=Noam%27s%20Morphe%20Patches%20(Fork))

## What's in it

- Chess.com 4.10.29: adds new Stockfish options and settings

## Getting it

1. Install Morphe Manager from [morphe.software](https://morphe.software).
2. On your phone, open [this link](https://morphe.software/add-source?github=loui771w/Chess-Morphe-Patches&name=Noam%27s%20Morphe%20Patches%20(Fork)) to add the source, or add `https://github.com/loui771w/Chess-Morphe-Patches` under Patch sources yourself.
3. Pick the app and the patches you want, and patch it.

Each app needs the version listed above, and you have to start from the stock app: patching a copy you already patched doesn't work, so if Manager picks your installed patched app, choose the original APK instead. Morphe Manager signs what it patches with its own key, so if the app is already installed with a different signature, like the Play Store version, uninstall it first.

Chess.com's Stockfish analysis patch downloads the official Stockfish 19 (80 MB) from Stockfish's GitHub while Manager patches, so patching chess.com with it needs internet.

## Building it

```sh
./gradlew buildAndroid
```

The bundle ends up in `patches/build/libs/`. You need JDK 17 or newer, the Android SDK, and a GitHub token with `read:packages`, because Morphe's Gradle plugin lives on GitHub Packages. Put the token in `~/.gradle/gradle.properties` as `gpr.user` (your GitHub name) and `gpr.key`.

## Credits

- Built on [Morphe](https://github.com/MorpheApp)'s patcher and patches template.
- Parts of the chess.com Stockfish analysis, Game Review, Lichess puzzles, bot and Play Coach patches and the clone option come from [PrathxmOp/Prathxm-Patches](https://github.com/PrathxmOp/Prathxm-Patches) (GPL-3.0).
- chess.com's Stockfish analysis runs [Stockfish](https://github.com/official-stockfish/Stockfish) 19 (GPL-3.0), the official arm64 build, which isn't in this repo or the bundle. Its Lichess puzzles come from the [Lichess puzzle database](https://database.lichess.org/#puzzles) and its opening names from [lichess-org/chess-openings](https://github.com/lichess-org/chess-openings), both CC0.
- Original patches by [Noamm](https://github.com/ImNoammm/Noams-Morphe-Patches).

## License

GPL-3.0. See [LICENSE](LICENSE).