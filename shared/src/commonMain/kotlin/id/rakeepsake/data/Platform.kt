package id.rakeepsake.data

enum class Platform(val label: String, val hint: String) {
    TIKTOK("TikTok", "username (mis. johndoe)"),
    TWITTER("Twitter / X", "username (mis. officialJKT48)"),
    INSTAGRAM("Instagram", "username (mis. jkt48.ella.a)"),
    SHOWROOM("SHOWROOM", "room_url_key dari profil (mis. name.of.room)"),
    IDN("IDN Live", "slug live (mis. username)");
}
