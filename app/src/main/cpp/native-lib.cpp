#include <jni.h>
#include <android/log.h>
#include <cstdio>
#include <cstring>
#include <cstdint>
#include <cstdlib>

#define TAG "NativeSecurity"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static bool isExpectedSignature(const jbyte* hash, jsize hashLen, const char* expectedHex) {
    if (hash == nullptr || hashLen != 32 || expectedHex == nullptr || std::strlen(expectedHex) != 64) {
        return false;
    }

    constexpr char kHexDigits[] = "0123456789abcdef";
    for (jsize i = 0; i < hashLen; ++i) {
        const auto byte = static_cast<uint8_t>(hash[i]);
        if (expectedHex[2 * i] != kHexDigits[byte >> 4] ||
            expectedHex[2 * i + 1] != kHexDigits[byte & 0x0f]) {
            return false;
        }
    }
    return true;
}

static void clearPendingException(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

static jint getSdkInt(JNIEnv* env) {
    jclass versionClass = env->FindClass("android/os/Build$VERSION");
    if (versionClass == nullptr) {
        clearPendingException(env);
        return 0;
    }

    jfieldID sdkIntField = env->GetStaticFieldID(versionClass, "SDK_INT", "I");
    if (sdkIntField == nullptr) {
        clearPendingException(env);
        return 0;
    }

    return env->GetStaticIntField(versionClass, sdkIntField);
}

static jobject getPackageInfoCompat(JNIEnv* env, jobject packageManager, jstring packageName, jint sdkInt) {
    jclass pmClass = env->GetObjectClass(packageManager);
    if (pmClass == nullptr) {
        clearPendingException(env);
        return nullptr;
    }

    constexpr jint kGetSignatures = 64;
    constexpr jint kGetSigningCertificates = 0x08000000;

    if (sdkInt >= 33) {
        jmethodID getPackageInfoLong = env->GetMethodID(
                pmClass,
                "getPackageInfo",
                "(Ljava/lang/String;Landroid/content/pm/PackageManager$PackageInfoFlags;)Landroid/content/pm/PackageInfo;");
        if (getPackageInfoLong != nullptr) {
            jclass flagsClass = env->FindClass("android/content/pm/PackageManager$PackageInfoFlags");
            if (flagsClass != nullptr) {
                jmethodID flagsOf = env->GetStaticMethodID(
                        flagsClass,
                        "of",
                        "(J)Landroid/content/pm/PackageManager$PackageInfoFlags;");
                if (flagsOf != nullptr) {
                    jobject flagsObj = env->CallStaticObjectMethod(
                            flagsClass,
                            flagsOf,
                            static_cast<jlong>(kGetSigningCertificates));
                    if (!env->ExceptionCheck() && flagsObj != nullptr) {
                        jobject packageInfo = env->CallObjectMethod(
                                packageManager,
                                getPackageInfoLong,
                                packageName,
                                flagsObj);
                        if (!env->ExceptionCheck()) {
                            return packageInfo;
                        }
                    }
                }
            }
        }
        clearPendingException(env);
    }

    jmethodID getPackageInfoInt = env->GetMethodID(
            pmClass, "getPackageInfo", "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
    if (getPackageInfoInt == nullptr) {
        clearPendingException(env);
        return nullptr;
    }

    const jint flags = (sdkInt >= 28) ? kGetSigningCertificates : kGetSignatures;
    jobject packageInfo = env->CallObjectMethod(packageManager, getPackageInfoInt, packageName, flags);
    if (env->ExceptionCheck()) {
        clearPendingException(env);
        return nullptr;
    }
    return packageInfo;
}

static jobjectArray getSignaturesCompat(JNIEnv* env, jobject packageInfo, jint sdkInt) {
    jclass piClass = env->GetObjectClass(packageInfo);
    if (piClass == nullptr) {
        clearPendingException(env);
        return nullptr;
    }

    if (sdkInt >= 28) {
        jfieldID signingInfoField = env->GetFieldID(
                piClass, "signingInfo", "Landroid/content/pm/SigningInfo;");
        if (signingInfoField != nullptr) {
            jobject signingInfo = env->GetObjectField(packageInfo, signingInfoField);
            if (!env->ExceptionCheck() && signingInfo != nullptr) {
                jclass signingInfoClass = env->GetObjectClass(signingInfo);
                if (signingInfoClass != nullptr) {
                    jmethodID getApkContentsSigners = env->GetMethodID(
                            signingInfoClass, "getApkContentsSigners", "()[Landroid/content/pm/Signature;");
                    if (getApkContentsSigners != nullptr) {
                        auto* signers = static_cast<jobjectArray>(
                                env->CallObjectMethod(signingInfo, getApkContentsSigners));
                        if (!env->ExceptionCheck() && signers != nullptr && env->GetArrayLength(signers) > 0) {
                            return signers;
                        }
                        clearPendingException(env);
                    }

                    jmethodID getSigningCertificateHistory = env->GetMethodID(
                            signingInfoClass,
                            "getSigningCertificateHistory",
                            "()[Landroid/content/pm/Signature;");
                    if (getSigningCertificateHistory != nullptr) {
                        auto* history = static_cast<jobjectArray>(
                                env->CallObjectMethod(signingInfo, getSigningCertificateHistory));
                        if (!env->ExceptionCheck() && history != nullptr && env->GetArrayLength(history) > 0) {
                            return history;
                        }
                        clearPendingException(env);
                    }
                }
            }
        }
        clearPendingException(env);
    }

    jfieldID signaturesField = env->GetFieldID(piClass, "signatures", "[Landroid/content/pm/Signature;");
    if (signaturesField == nullptr) {
        clearPendingException(env);
        return nullptr;
    }

    auto* signatures = static_cast<jobjectArray>(env->GetObjectField(packageInfo, signaturesField));
    if (env->ExceptionCheck()) {
        clearPendingException(env);
        return nullptr;
    }
    return signatures;
}

static void nativeVerifySignature(JNIEnv* env, jclass /* clazz */, jobject context,
                                  jstring expectedCertificateSha256) {
    const jint sdkInt = getSdkInt(env);
    if (sdkInt < 24) {
        LOGE("Unsupported SDK_INT: %d", sdkInt);
        abort();
    }

    jclass contextClass = env->GetObjectClass(context);
    jmethodID getPackageManager = env->GetMethodID(
            contextClass, "getPackageManager", "()Landroid/content/pm/PackageManager;");
    jobject packageManager = env->CallObjectMethod(context, getPackageManager);

    jmethodID getPackageName = env->GetMethodID(
            contextClass, "getPackageName", "()Ljava/lang/String;");
    jstring packageName = static_cast<jstring>(env->CallObjectMethod(context, getPackageName));

    jobject packageInfo = getPackageInfoCompat(env, packageManager, packageName, sdkInt);
    if (packageInfo == nullptr) {
        LOGE("Failed to get PackageInfo");
        abort();
    }

    jobjectArray signatures = getSignaturesCompat(env, packageInfo, sdkInt);
    if (signatures == nullptr || env->GetArrayLength(signatures) == 0) {
        LOGE("No signatures found");
        abort();
    }

    jobject signature = env->GetObjectArrayElement(signatures, 0);
    jclass sigClass = env->GetObjectClass(signature);
    jmethodID toByteArray = env->GetMethodID(sigClass, "toByteArray", "()[B");
    jbyteArray signatureBytes = static_cast<jbyteArray>(env->CallObjectMethod(signature, toByteArray));

    jclass mdClass = env->FindClass("java/security/MessageDigest");
    jmethodID getInstance = env->GetStaticMethodID(
            mdClass, "getInstance", "(Ljava/lang/String;)Ljava/security/MessageDigest;");
    jstring sha256 = env->NewStringUTF("SHA-256");
    jobject md = env->CallStaticObjectMethod(mdClass, getInstance, sha256);

    jmethodID digest = env->GetMethodID(mdClass, "digest", "([B)[B");
    jbyteArray hashBytes = static_cast<jbyteArray>(env->CallObjectMethod(md, digest, signatureBytes));

    const jsize hashLen = env->GetArrayLength(hashBytes);
    jbyte* hash = env->GetByteArrayElements(hashBytes, nullptr);
    const char* expectedHex = env->GetStringUTFChars(expectedCertificateSha256, nullptr);
    const bool match = isExpectedSignature(hash, hashLen, expectedHex);
    if (expectedHex != nullptr) {
        env->ReleaseStringUTFChars(expectedCertificateSha256, expectedHex);
    }
    if (hash != nullptr) {
        env->ReleaseByteArrayElements(hashBytes, hash, JNI_ABORT);
    }

    if (!match) {
        LOGE("Signature verification failed");
        abort();
    }
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        return JNI_ERR;
    }

    jclass signatureCls = env->FindClass("org/example/fireflyvpn/util/SignatureVerifier");
    if (signatureCls == nullptr) {
        return JNI_ERR;
    }
    JNINativeMethod signatureMethods[] = {
            {"verifySignature", "(Landroid/content/Context;Ljava/lang/String;)V",
             reinterpret_cast<void*>(nativeVerifySignature)}
    };
    if (env->RegisterNatives(signatureCls, signatureMethods, 1) != JNI_OK) {
        return JNI_ERR;
    }

    return JNI_VERSION_1_6;
}
