package no.oktodrive.app

/** Initial TS3 test configuration; no credentials or administrative keys. */
internal data class TeamSpeakTestProfile(
    val host: String = "ts.veiensvenner.no",
    val port: Int = 9987,
    val nickname: String = "OktoDrive TS Test"
) {
    init {
        require(host.isNotBlank())
        require(port in 1..65535)
        require(nickname.isNotBlank())
    }
}
