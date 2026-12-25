#!/usr/bin/env bash
# Create the Android app module (settings, app/build.gradle.kts, MainActivity,
# manifest, strings). Linux port of initial-setup.ps1.
set -Eeuo pipefail
export LC_COLLATE=C   # keep [A-Za-z] ranges ASCII-only in the validators

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"

PROJECT_NAME=''
APP_NAME=''
PACKAGE_NAME=''
MINIMUM_SDK=0
TARGET_SDK=0
COMPILE_SDK=0
NON_INTERACTIVE=0

usage() {
    cat <<'USAGE'
Usage: ./initial-setup.sh [options]

  --project-name NAME    Project name (letters, numbers, hyphen, underscore)
  --app-name NAME        Name shown on the phone (1-60 characters)
  --package-name ID      Unique package name, e.g. com.example.myapp
  --minimum-sdk N        Minimum Android API (24-100, default 24)
  --compile-sdk N        Compile Android API (default 36)
  --target-sdk N         Target Android API (default: compile API)
  --non-interactive      Never prompt; fail if a value is missing

Without options the script asks for each value.
USAGE
}

fail() {
    printf '[ERROR] %s\n' "$1" >&2
    exit 1
}

while (($#)); do
    case $1 in
        --project-name) (($# >= 2)) || fail '--project-name needs a value.'; PROJECT_NAME=$2; shift ;;
        --project-name=*) PROJECT_NAME=${1#*=} ;;
        --app-name) (($# >= 2)) || fail '--app-name needs a value.'; APP_NAME=$2; shift ;;
        --app-name=*) APP_NAME=${1#*=} ;;
        --package-name) (($# >= 2)) || fail '--package-name needs a value.'; PACKAGE_NAME=$2; shift ;;
        --package-name=*) PACKAGE_NAME=${1#*=} ;;
        --minimum-sdk) (($# >= 2)) || fail '--minimum-sdk needs a value.'; MINIMUM_SDK=$2; shift ;;
        --minimum-sdk=*) MINIMUM_SDK=${1#*=} ;;
        --compile-sdk) (($# >= 2)) || fail '--compile-sdk needs a value.'; COMPILE_SDK=$2; shift ;;
        --compile-sdk=*) COMPILE_SDK=${1#*=} ;;
        --target-sdk) (($# >= 2)) || fail '--target-sdk needs a value.'; TARGET_SDK=$2; shift ;;
        --target-sdk=*) TARGET_SDK=${1#*=} ;;
        --non-interactive) NON_INTERACTIVE=1 ;;
        -h | --help) usage; exit 0 ;;
        *) fail "Unknown option: $1 (see --help)." ;;
    esac
    shift
done

trim() {
    local s=$1
    s=${s#"${s%%[![:space:]]*}"}
    s=${s%"${s##*[![:space:]]}"}
    printf '%s' "$s"
}

for sdk_value in "$MINIMUM_SDK" "$TARGET_SDK" "$COMPILE_SDK"; do
    [[ $sdk_value =~ ^[0-9]+$ ]] || fail 'SDK options must be whole numbers.'
done

# ------------------------------------------------------------- validators ----

valid_project() { [[ $1 =~ ^[A-Za-z][A-Za-z0-9_-]*$ ]]; }
valid_app_name() { [[ -n $(trim "$1") ]] && ((${#1} <= 60)); }
valid_package() { [[ $1 =~ ^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$ ]]; }
SDK_MIN=0 SDK_MAX=0
valid_sdk() { [[ $1 =~ ^[0-9]+$ ]] && (($1 >= SDK_MIN && $1 <= SDK_MAX)); }

# ask_value LABEL PROVIDED DEFAULT VALIDATOR ERROR_MESSAGE -> sets ANSWER
ask_value() {
    local label=$1 provided=$2 default=$3 validator=$4 error_message=$5
    while true; do
        if [[ -n $(trim "$provided") ]]; then
            ANSWER=$(trim "$provided")
        else
            if ((NON_INTERACTIVE)); then
                fail "Missing $label. Supply it as an option when using --non-interactive."
            fi
            if ! read -r -p "$label [$default]: " ANSWER; then
                fail "Missing $label (no input available). Supply it as an option or run in a terminal."
            fi
            ANSWER=$(trim "$ANSWER")
            [[ -n $ANSWER ]] || ANSWER=$default
        fi
        if "$validator" "$ANSWER"; then
            return 0
        fi
        if [[ -n $(trim "$provided") ]] || ((NON_INTERACTIVE)); then
            fail "$error_message"
        fi
        printf '[ERROR] %s\n' "$error_message" >&2
    done
}

# ask_sdk LABEL VALUE DEFAULT MIN MAX -> sets ANSWER
ask_sdk() {
    local label=$1 value=$2 default=$3
    SDK_MIN=$4 SDK_MAX=$5
    local provided=''
    ((value > 0)) && provided=$value
    ask_value "$label" "$provided" "$default" valid_sdk "$label must be a whole number from $SDK_MIN to $SDK_MAX."
}

# ----------------------------------------------------------- preconditions ----

read -r -d '' SETTINGS_TEMPLATE <<'TEMPLATE' || true
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "__PROJECT__"
include(":app")
TEMPLATE

ROOT_BUILD=$ROOT/build.gradle.kts
SETTINGS_PATH=$ROOT/settings.gradle.kts
APP_PATH=$ROOT/app

[[ -f $ROOT_BUILD ]] || fail 'Template build.gradle.kts is missing. Restore it from Git before running initial setup.'
grep -qE 'id\("com\.android\.application"\)' "$ROOT_BUILD" ||
    fail 'Template build.gradle.kts does not declare the Android application plugin.'
[[ ! -e $APP_PATH ]] || fail 'This project already has an app folder. Initial setup will not overwrite it.'

if [[ -f $SETTINGS_PATH ]]; then
    existing=$(tr -d '\r' <"$SETTINGS_PATH" |
        sed -E 's/^rootProject\.name = "[A-Za-z][A-Za-z0-9_-]*"$/rootProject.name = "__PROJECT__"/')
    if [[ $(trim "$existing") != "$(trim "$SETTINGS_TEMPLATE")" ]]; then
        fail 'Existing settings.gradle.kts differs from this template. Initial setup will not replace your edits.'
    fi
fi

# ------------------------------------------------------------------ prompts ----

ask_value 'Project name (letters, numbers, hyphen)' "$PROJECT_NAME" 'MyApp' valid_project \
    'Project name must start with a letter and contain only letters, numbers, hyphen, or underscore. Example: CampusApp.'
PROJECT_NAME=$ANSWER
ask_value 'Name shown on the phone' "$APP_NAME" "$PROJECT_NAME" valid_app_name 'App name must contain 1 to 60 characters.'
APP_NAME=$ANSWER
ask_value 'Unique package name' "$PACKAGE_NAME" 'com.example.myapp' valid_package \
    'Package name must look like com.example.myapp and use lowercase letters, numbers, and underscores.'
PACKAGE_NAME=$ANSWER
ask_sdk 'Minimum Android API' "$MINIMUM_SDK" 24 24 100
MINIMUM_SDK=$ANSWER
ask_sdk 'Compile Android API' "$COMPILE_SDK" 36 "$MINIMUM_SDK" 100
COMPILE_SDK=$ANSWER
ask_sdk 'Target Android API' "$TARGET_SDK" "$COMPILE_SDK" "$MINIMUM_SDK" "$COMPILE_SDK"
TARGET_SDK=$ANSWER

# ------------------------------------------------------------------ files ----

APP_BUILD_FILE=$APP_PATH/build.gradle.kts
ACTIVITY_FILE=$APP_PATH/src/main/java/${PACKAGE_NAME//.//}/MainActivity.kt
MANIFEST_FILE=$APP_PATH/src/main/AndroidManifest.xml
STRINGS_FILE=$APP_PATH/src/main/res/values/strings.xml
SPLASH_FILE=$APP_PATH/src/main/res/drawable/splash.xml
THEMES_FILE=$APP_PATH/src/main/res/values/themes.xml
for file in "$APP_BUILD_FILE" "$ACTIVITY_FILE" "$MANIFEST_FILE" "$STRINGS_FILE"; do
    [[ ! -e $file ]] || fail "Refusing to replace an existing file: $file"
done

SETTINGS=${SETTINGS_TEMPLATE//__PROJECT__/$PROJECT_NAME}

read -r -d '' APP_BUILD <<'TEMPLATE' || true
import java.util.Properties

plugins { id("com.android.application") }

val signingProperties = Properties()
val signingFile = rootProject.file("keystore.properties")
if (signingFile.isFile) signingFile.inputStream().use { signingProperties.load(it) }
val signingKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val releaseSigningReady = signingKeys.all { !signingProperties.getProperty(it).isNullOrBlank() } &&
    rootProject.file(signingProperties.getProperty("storeFile", "missing")).isFile
if (gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) } && !releaseSigningReady) {
    throw GradleException("Release signing is not configured. Run scripts/setup-keys.sh (Linux) or scripts\\setup-keys.ps1 (Windows) first.")
}

android {
    namespace = "__PACKAGE__"
    compileSdk = __COMPILE__
    defaultConfig {
        applicationId = "__PACKAGE__"
        minSdk = __MINIMUM__
        targetSdk = __TARGET__
        versionCode = 1
        versionName = "1.0"
    }
    signingConfigs {
        if (releaseSigningReady) create("release") {
            storeFile = rootProject.file(signingProperties.getProperty("storeFile"))
            storePassword = signingProperties.getProperty("storePassword")
            keyAlias = signingProperties.getProperty("keyAlias")
            keyPassword = signingProperties.getProperty("keyPassword")
            enableV1Signing = false
            enableV2Signing = true
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    packaging {
        resources {
            // Remove this Kotlin metadata exclusion if the app later needs Kotlin reflection.
            excludes += setOf(
                "kotlin/**",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "META-INF/version-control-info.textproto"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
TEMPLATE
APP_BUILD=${APP_BUILD//__PACKAGE__/$PACKAGE_NAME}
APP_BUILD=${APP_BUILD//__COMPILE__/$COMPILE_SDK}
APP_BUILD=${APP_BUILD//__MINIMUM__/$MINIMUM_SDK}
APP_BUILD=${APP_BUILD//__TARGET__/$TARGET_SDK}

read -r -d '' ACTIVITY <<'TEMPLATE' || true
package __PACKAGE__

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_App)
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = getString(R.string.app_name)
            gravity = Gravity.CENTER
            textSize = 24f
        })
    }
}
TEMPLATE
ACTIVITY=${ACTIVITY//__PACKAGE__/$PACKAGE_NAME}

read -r -d '' MANIFEST <<'TEMPLATE' || true
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application android:label="@string/app_name" android:icon="@mipmap/ic_launcher" android:theme="@style/Theme.App">
        <activity android:name=".MainActivity" android:exported="true" android:theme="@style/Theme.Splash">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
TEMPLATE

read -r -d '' SPLASH <<'TEMPLATE' || true
<?xml version="1.0" encoding="utf-8"?>
<layer-list xmlns:android="http://schemas.android.com/apk/res/android">
    <item android:drawable="@drawable/ic_launcher_background" />
    <item
        android:width="240dp"
        android:height="240dp"
        android:gravity="center"
        android:drawable="@drawable/ic_launcher_foreground" />
</layer-list>
TEMPLATE

read -r -d '' THEMES <<'TEMPLATE' || true
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <style name="Theme.App" parent="@android:style/Theme.Material.Light.NoActionBar" />
    <style name="Theme.Splash" parent="Theme.App">
        <item name="android:windowBackground">@drawable/splash</item>
    </style>
</resources>
TEMPLATE

# Escape for an Android string resource: \ ' " first, then the XML characters.
# (A leading @ or ? would otherwise be read as a resource reference.)
safe_app_name=$(printf '%s' "$APP_NAME" | sed \
    -e 's/\\/\\\\/g' \
    -e "s/'/\\\\'/g" \
    -e 's/"/\\"/g' \
    -e 's/&/\&amp;/g' \
    -e 's/</\&lt;/g' \
    -e 's/>/\&gt;/g' \
    -e 's/^[@?]/\\&/')
STRINGS="<resources><string name=\"app_name\">$safe_app_name</string></resources>"

write_file() {
    mkdir -p "$(dirname "$1")"
    printf '%s\n' "$2" >"$1"
}
write_file "$SETTINGS_PATH" "$SETTINGS"
write_file "$APP_BUILD_FILE" "$APP_BUILD"
write_file "$ACTIVITY_FILE" "$ACTIVITY"
write_file "$MANIFEST_FILE" "$MANIFEST"
write_file "$STRINGS_FILE" "$STRINGS"
write_file "$SPLASH_FILE" "$SPLASH"
write_file "$THEMES_FILE" "$THEMES"

# Make the launcher scripts runnable (zip downloads drop the executable bit).
chmod +x "$ROOT/gradlew" "$ROOT"/scripts/*.sh 2>/dev/null || true

if [[ -t 1 ]]; then green=$'\033[32m' reset=$'\033[0m'; else green='' reset=''; fi
printf '%s[OK] Android project created.%s\n' "$green" "$reset"
echo "Project: $PROJECT_NAME"
echo "App: $APP_NAME"
echo "Package: $PACKAGE_NAME"
echo 'Next: run ./scripts/setup-environment.sh, then ./scripts/apk.sh'
