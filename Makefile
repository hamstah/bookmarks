KEY_DIR ?= $(HOME)/bookmarks-keys
export BOOKMARKS_UPDATE_CERT ?= $(KEY_DIR)/cert/certificate.pem
APK ?= .ota/bookmarks-release.apk
ARCH ?= arm64-v8a
APKSIGNER ?= $(ANDROID_HOME)/build-tools/37.0.0/apksigner
ADB ?= $(ANDROID_HOME)/platform-tools/adb

.PHONY: help ota-keys ota-apk ota-install ota-export ota-publish ota-release ota-native ota-advertise ota-serve
help:
	@printf '%s\n' \
	  'ota-keys       Generate separate Android and Expo signing identities once' \
	  'ota-apk        Build and sign a standalone APK (ARCH=arm64-v8a by default)' \
	  'ota-install    Install the signed APK with adb, keeping data' \
	  'ota-release    Default: publish JS, web, policies and assets with Expo' \
	  'ota-native     Native changes: build, sign and publish a full APK upgrade' \
	  'ota-serve      Advertise the .local name and serve both updates on the LAN' \
	  'ota-advertise  Advertise the .local name only'

ota-keys:
	@test ! -e "$(KEY_DIR)" || { echo 'Signing directory already exists. Do not replace installed keys.' >&2; exit 1; }
	umask 077; mkdir "$(KEY_DIR)" && mkdir "$(KEY_DIR)/android" && \
	  openssl genpkey -quiet -algorithm RSA -pkeyopt rsa_keygen_bits:3072 | \
	  openssl pkcs8 -topk8 -nocrypt -outform DER -out "$(KEY_DIR)/android/key.der" && \
	  openssl req -new -x509 -key "$(KEY_DIR)/android/key.der" -keyform DER -subj '/CN=Bookmarks Android/' \
	    -days 10950 -sha256 -out "$(KEY_DIR)/android/certificate.pem" && \
	  npx --no-install expo-updates codesigning:generate --key-output-directory "$(KEY_DIR)/ota" \
	    --certificate-output-directory "$(KEY_DIR)/cert" --certificate-validity-duration-years 10 --certificate-common-name Bookmarks

ota-apk:
	@test -f "$(BOOKMARKS_UPDATE_CERT)" && test -f "$(KEY_DIR)/android/key.der" || { echo 'Missing signing material. Run make ota-keys on first setup.' >&2; exit 1; }
	cd android && NODE_ENV=production ./gradlew :app:assembleRelease -PreactNativeArchitectures=$(ARCH)
	mkdir -p "$(dir $(APK))"
	"$(APKSIGNER)" sign --key "$(KEY_DIR)/android/key.der" --cert "$(KEY_DIR)/android/certificate.pem" \
	  --out "$(APK)" android/app/build/outputs/apk/release/app-release-unsigned.apk
	"$(APKSIGNER)" verify "$(APK)"

ota-install:
	"$(ADB)" install -r "$(APK)"

ota-export:
	npm run ota:export

ota-publish:
	BOOKMARKS_UPDATE_PRIVATE_KEY="$(KEY_DIR)/ota/private-key.pem" npm run ota:publish

ota-release: ota-export
	$(MAKE) ota-publish

ota-native: ota-apk
	BOOKMARKS_KEY_DIR="$(KEY_DIR)" node scripts/ota.mjs publish-apk "$(APK)"

ota-advertise:
	npm run ota:advertise

ota-serve:
	npm run ota:serve
