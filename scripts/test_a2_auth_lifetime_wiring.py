"""Focused source-order proof; Android retirement/cookie persistence remains a platform test."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


class A2AuthLifetimeWiringTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = (ROOT / "app/src/main/java/app/grandvisor/AppState.kt").read_text()

    def test_signout_revokes_persisted_account_before_platform_retirement(self):
        signout = self.source.split("fun signOut() {", 1)[1].split("fun choosePlatform(", 1)[0]
        revoke = ["cleanup.run { invalidatePlayOffers() }", "cleanup.run { playbackWork.cancelOffer() }",
                  "cleanup.run { invalidateCatalogue(clearPublished=true) }",
                  "cleanup.run { PlanRMediaTransport.authorizationChanged() }",
                  "cleanup.run { TokenStore.clear(context) }", "cleanup.run { LoginCookie.clear() }",
                  "cleanup.run { api = F1TvApi(userAgent, chromeMajor) }"]
        self.assertLess(signout.index("loginEpoch.invalidate()"), signout.index("auth = AuthState.SIGNED_OUT"))
        self.assertIn("val cleanup=app.grandvisor.tiled.ArchiveRetirementSteps()", signout)
        for step in revoke:
            self.assertLess(signout.index("auth = AuthState.SIGNED_OUT"), signout.index(step))
            self.assertLess(signout.index(step), signout.index("cleanup.run { stopAll() }"))
        self.assertLess(signout.index("cleanup.run { stopAll() }"), signout.index("cleanup.finish()"))
        self.assertIn("throw failure", signout)

    def test_past_calendar_and_channels_cannot_publish_obsolete_api_result(self):
        invalidate = self.source.split("private fun invalidateCatalogue(", 1)[1].split("private fun catalogueCurrent(", 1)[0]
        self.assertIn("pastWeekends.clear();classicVideos.clear();channelsByContent.clear()", invalidate)
        self.assertIn("sessionRefs.keys.retainAll(installedContent)", invalidate)
        calendar = self.source.split("fun loadCatalogueSeason(", 1)[1].split("// Session reminders.", 1)[0]
        self.assertIn('loadCataloguePage("calendar:$year", { it.calendar(year) })', calendar)
        self.assertIn('loadCataloguePage("classic:$year", { it.seasonVideos(year) })', calendar)
        self.assertIn("if (year != season) loadCatalogueSeason(year)", calendar)
        search = (ROOT / "app/src/main/java/app/grandvisor/CatalogueSearchScreen.kt").read_text()
        self.assertIn("loadSearchYears(years)", search)
        self.assertLess(search.index("app.catalogueEpoch == epoch"), search.index("app.loadCatalogueSeason(year)?.join()"))
        self.assertIn("app.submittedCatalogueQuery == queryText", search)
        self.assertNotIn("years.chunked", search)
        self.assertIn("cleanup.run { api.retireVideoRequests() }", self.source)
        channels = self.source.split("private suspend fun channelsOf(", 1)[1].split("// Saving and resuming.", 1)[0]
        self.assertIn("val owner=api", channels)
        self.assertIn("val generation=catalogueGeneration", channels)
        guard = channels.index("if(!catalogueCurrent(generation,owner))")
        self.assertLess(channels.index("val video=owner.contentVideo(contentId)"), guard)
        self.assertLess(channels.index("currentCoroutineContext().ensureActive()"), guard)
        self.assertLess(guard, channels.index("sessionRefs[contentId] ="))
        self.assertLess(guard, channels.index("channelsByContent[contentId] = it"))
        owner = self.source.split("private fun catalogueCurrent(", 1)[1].split("fun loadHome()", 1)[0]
        self.assertIn("catalogueAccepting()&&catalogueGeneration == generation && api === owner", owner)


if __name__ == "__main__":
    unittest.main()
