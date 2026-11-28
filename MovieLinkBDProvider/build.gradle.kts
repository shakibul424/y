version = 2

cloudstream {
    language = "bn"

    description = "MovieLinkBD – Bangla / Hindi / English Movies, Series & Drama with HLS streaming"

    authors = listOf("ShaKiBul")

    status = 1

    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "AsianDrama",
        "Anime"
    )

    iconUrl = "https://pub-69b6234af505413bbeac2bbc8039195c.r2.dev/img/kmovielinkbd.png"
}

android {
    buildFeatures {
        buildConfig = true
    }
}
