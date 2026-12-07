// Android Hermes Agent — root build file.
// Sirf plugin versions yaha pakke hain; koi plugin yaha apply nahi hota.
//
// Versions ka saboot:
// - Kotlin 1.9.20 + serialization plugin 1.9.20: CLAUDE_CODE_PLAN.md Step 1.
// - AGP 8.5.2: plan me AGP version nahi tha — yeh ek sthir jaana-maana version
//   hai jo Kotlin 1.9.20 ke saath chalta hai (Gradle 8.7+, JDK 17 chahiye).
// - KSP 1.9.20-1.0.14: Kotlin 1.9.20 ke saath milta jaana-maana KSP version,
//   Room compiler ke liye.
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.20" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "1.9.20" apply false
    id("com.google.devtools.ksp") version "1.9.20-1.0.14" apply false
}
