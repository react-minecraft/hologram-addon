<div align="center">

<a href="https://git.io/typing-svg"><img src="https://readme-typing-svg.demolab.com?font=Manrope&weight=700&size=38&pause=1000&color=782DFF&background=FFFFFF00&center=true&vCenter=true&width=700&lines=Hologram+Addon" alt="Hologram Addon Typing SVG"/></a>

<p>Голограммы над игроками для React</p>

<p>
  <a href="https://github.com/react-minecraft/hologram-addon/blob/master/LICENSE">
    <img src="https://img.shields.io/github/license/react-minecraft/hologram-addon?style=plastic&logo=opensourceinitiative&logoColor=white" alt="License">
  </a>
  <a href="https://github.com/react-minecraft/hologram-addon/actions/workflows/build.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/react-minecraft/hologram-addon/build.yml?branch=master&style=plastic&logo=github&logoColor=white" alt="Build">
  </a>
</p>

<p>
  <a href="https://react-ac.space"><img src="https://img.shields.io/badge/Website-EB2544?style=plastic&logo=googlechrome&logoColor=white" alt="Website"/></a>
  <a href="https://t.me/react_ac"><img src="https://img.shields.io/badge/Telegram-26A5E4?style=plastic&logo=telegram&logoColor=white" alt="Telegram"/></a>
  <a href="https://t.me/react_ac_support"><img src="https://img.shields.io/badge/Support-555555?style=plastic&logo=telegram&logoColor=white" alt="Support"/></a>
</p>

</div>

---

## Что это?

- Аддон для плагина [React](https://github.com/react-minecraft/plugin): показывает над игроком голограмму со
  статистикой проверок (средняя и максимальная вероятность, последние результаты).
- На клиентах 1.19.4+ использует Text Display, на старых версиях — стойки для брони.
- Видят голограммы только игроки с правом `react.hologram.view`.

## Команды

| Команда | Право |
|---|---|
| `/react hologram reload` | `react.hologram.reload` |
| `/react hologram resync [игроки]` | `react.hologram.resync` |
| `/react hologram focus [игрок]` | `react.hologram.view`, сборка Bukkit 2.0.0 |

На Paper и Leaf команда `/react hologram focus Nori` оставит для наблюдателя одну цель. Повторный вызов без аргумента возвращает общий режим. Фокус не меняет отображение у коллег и не отменяет ограничения видимости. При выходе наблюдателя или цели выбор сбрасывается. Текст и звук подтверждения меняются в `focus.selected` и `focus.cleared`. В `focus.selected` доступна подстановка `{target}`.

## Конфиг

```yaml
settings:
  text:
    lines:
      - "<white>ᴀᴠɢ </white>{statistic:avg-probability:colored}"
      - "{history:last-5}"
    statistic:
      window: 5 # последние N проверок для avg/max/min; 0 — вся история
  text-display:
    y-offset: 2.45
    text-scale: 0.65
```

## Установка

1. Соберите аддон или скачайте подходящий jar из [GitHub Releases](https://github.com/react-minecraft/hologram-addon/releases/latest). Нужен React с API 2.
2. Выберите JAR под свою платформу: `ReactHologramAddon-bukkit-<версия>.jar`, `ReactHologramAddon-fabric-<версия>.jar`, `ReactHologramAddon-sponge-<версия>.jar` или `ReactHologramAddon-minestom-<версия>.jar`.
3. Положите JAR в папку `addons/` внутри каталога данных React. Для Bukkit/Paper это `plugins/React/addons/`, для Fabric — `config/react/addons/`; Sponge использует каталог данных плагина React, а Minestom — путь, переданный хостом в `MinestomRuntime.start`.
4. Перезапустите сервер или выполните `/react reboot addons`. Конфиг появится в каталоге данных аддона.

## Сборка

Для сборки нужен JDK 25.

```bash
./gradlew build
```

JAR выбранной платформы лежит в `platform/<платформа>/build/libs/` и называется `ReactHologramAddon-<платформа>-<версия>.jar`.

## Лицензия

См. [LICENSE](LICENSE).
