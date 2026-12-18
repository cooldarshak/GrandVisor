package app.grandvisor

import org.junit.Test

class CampaignExitTest {
    @Test fun accidentalBackCannotRetireThePlayer() {
        val exit = CampaignExit()
        check(!exit.request(CampaignExit.Source.BACK, 100))
        check(!exit.request(CampaignExit.Source.BACK, 3101))
        check(!exit.request(CampaignExit.Source.CLOSE, 3200))
        check(exit.confirmed == null)
        check(exit.request(CampaignExit.Source.CLOSE, 3400))
        check(exit.confirmed == CampaignExit.Source.CLOSE)
        check(!CampaignExit().request(CampaignExit.Source.BACK, 3500))
    }
}
