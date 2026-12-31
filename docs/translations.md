# Translations

English string resources are saved in the
[localization module's strings.xml file](https://github.com/auris-fm/auris-android/blob/main/modules/services/localization/src/main/res/values/strings.xml).
The other languages we support live next to it in the `values-<locale>/strings.xml` files of the
same module.

Translations stay in this repo: adding or editing a translation means editing the matching
`values-<locale>/strings.xml` file directly. The release process does not pull translations from
an external service, so anything you add to a locale file is what ships.
