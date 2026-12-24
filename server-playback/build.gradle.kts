// Playback: transcoding to HLS through FFmpeg, transcoding sessions, cleanup (MEDIA-PIPELINE).
plugins { `java-library` }

dependencies {
    api(project(":server-platform"))
    implementation(libs.slf4j.api)
    testImplementation(libs.kotlin.test)
}
