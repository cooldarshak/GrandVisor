"""Exact PLAY route ownership proof; no network or endpoint probes."""
from pathlib import Path
import unittest


class SharedPlayOfferWiringTest(unittest.TestCase):
    def test_transient_shared_failure_cannot_change_route_or_send_standalone(self):
        source = (Path(__file__).resolve().parents[1] / "app/src/main/java/app/grandvisor/AppState.kt").read_text()
        offer = source.split("private suspend fun resolveOffer(", 1)[1].split("private fun MultiPlay.channelStream(", 1)[0]
        self.assertIn("owner.tier !in NO_VIDEO_TIERS&&!owner.hasMultiview", offer)
        direct = offer.split("if(knownSinglePlan)", 1)[1].split("// G09 renders", 1)[0]
        self.assertIn("return@withLock", direct)
        self.assertIn('ordinaryOffer("SINGLE_PLAN")', direct)
        self.assertNotIn("multiPlay", direct)
        ordinary_route = offer.split("suspend fun ordinaryOffer(", 1)[1].split("val knownSinglePlan", 1)[0]
        self.assertIn("fetch(phase) { owner.contentPlay(contentId, channelId, fallback) }", ordinary_route)
        self.assertIn("catch (error: F1TvHttpException)", ordinary_route)
        self.assertIn("!knownReplay || channelId == null || !permitsArchiveDefaultOffer(error)", ordinary_route)
        self.assertLess(ordinary_route.index("singleOrNull { it.isDefault }?.channelId != channelId"),
                        ordinary_route.index("owner.archiveDefaultPlay(contentId, channelId)"))
        shared = offer.split('stage("SHARED_REQUEST")', 1)[1].split("val session = sessions[contentId]", 1)[0]
        self.assertIn("catch (ordinary: SharedPlayOrdinaryOffer)", shared)
        self.assertNotIn("catch (e: Exception)", shared)
        self.assertLess(shared.index("requireCurrent()"), shared.index("singleSessionOnly += contentId"))
        self.assertIn("if(ordinary.channelId==channel.channelId)return@withLock ordinary.offer", shared)
        self.assertIn("!canRequestOrdinaryArchive() || !permitsOrdinaryReplayOffer(error)", shared)
        self.assertIn('stage("FALLBACK_REQUEST")', offer)


if __name__ == "__main__":
    unittest.main()
