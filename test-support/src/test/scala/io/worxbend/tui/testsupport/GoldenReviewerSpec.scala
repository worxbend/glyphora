package io.worxbend.tui.testsupport

import io.worxbend.tui.core.{Buffer, Color, Event, KeyCode, KeyEvent, KeyModifiers, Rect, Size}

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Files

final class GoldenReviewerSpec extends AnyFunSuite:

  test("navigates with next, previous, select, skipCurrent, and clamps bounds"):
    TempWorkspace.withWorkspace("glyphora-reviewer-nav") { dir =>
      val diffs   = sampleDiffs(dir)
      val session = GoldenReviewSession(diffs, Some(dir))
      assert(session.currentIndex == 0)
      session.previous()
      assert(session.currentIndex == 0)

      session.next()
      assert(session.currentIndex == 1)
      session.skipCurrent()
      assert(session.currentIndex == 2)
      session.next()
      assert(session.currentIndex == 2)

      session.select(-5)
      assert(session.currentIndex == 0)
      session.select(99)
      assert(session.currentIndex == 2)
      assert(session.summary == ReviewSummary(accepted = 0, rejected = 0, pending = 3))
      assert(session.summary.total == 3)
    }

  test("acceptCurrent writes actual content verbatim and updates summary"):
    TempWorkspace.withWorkspace("glyphora-reviewer-accept") { dir =>
      val fixture = dir.resolve("golden/header.txt")
      Files.createDirectories(fixture.getParent)
      Files.writeString(fixture, "old header\n")

      val diff    = GoldenDiff("header", fixture, "old header\n", "new header\n")
      val session = GoldenReviewSession(IndexedSeq(diff), Some(dir))

      assert(session.acceptCurrent() == Right(()))
      assert(Files.readString(fixture) == "new header\n")
      assert(session.currentDecision.contains(ReviewDecision.Accepted))
      assert(session.lastError.isEmpty)
      assert(session.summary == ReviewSummary(accepted = 1, rejected = 0, pending = 0))
    }

  test("rejectCurrent updates decision without modifying the fixture file"):
    TempWorkspace.withWorkspace("glyphora-reviewer-reject") { dir =>
      val fixture = dir.resolve("golden/footer.txt")
      Files.createDirectories(fixture.getParent)
      Files.writeString(fixture, "original footer")

      val diff    = GoldenDiff("footer", fixture, "original footer", "changed footer")
      val session = GoldenReviewSession(IndexedSeq(diff), Some(dir))

      session.rejectCurrent()
      assert(Files.readString(fixture) == "original footer")
      assert(session.currentDecision.contains(ReviewDecision.Rejected))
      assert(session.summary == ReviewSummary(accepted = 0, rejected = 1, pending = 0))
    }

  test("acceptCurrent rejects symlink files, symlink parent directories, and escaping paths"):
    TempWorkspace.withWorkspace("glyphora-reviewer-sec") { root =>
      val base    = root.resolve("base")
      val outside = root.resolve("outside.txt")
      Files.createDirectories(base.resolve("golden"))
      Files.writeString(outside, "untouched")

      val fileLink = base.resolve("golden/link.txt")
      Files.createSymbolicLink(fileLink, outside)

      val outsideDir = root.resolve("outside-dir")
      Files.createDirectories(outsideDir)
      val dirTarget  = outsideDir.resolve("nested.txt")
      Files.writeString(dirTarget, "untouched-dir")
      val dirLink    = base.resolve("linked-dir")
      Files.createSymbolicLink(dirLink, outsideDir)

      val traversalPath = base.resolve("golden/../../outside.txt")
      val siblingEscape = root.resolve("outside.txt")
      val hiddenName    = base.resolve("golden/.hidden")

      val diffs = IndexedSeq(
        GoldenDiff("file-link", fileLink, "old", "evil"),
        GoldenDiff("dir-link", dirLink.resolve("nested.txt"), "old", "evil"),
        GoldenDiff("traversal", traversalPath, "old", "evil"),
        GoldenDiff("outside", siblingEscape, "old", "evil"),
        GoldenDiff("hidden", hiddenName, "old", "evil"),
        GoldenDiff("dir-target", base.resolve("golden"), "old", "evil"),
      )

      val session = GoldenReviewSession(diffs, Some(base))
      for i <- diffs.indices do
        session.select(i)
        assert(session.acceptCurrent().isLeft, s"expected refusal for ${diffs(i).name}")
        assert(session.decisionAt(i).contains(ReviewDecision.Pending))
        assert(session.lastError.nonEmpty)

      assert(Files.readString(outside) == "untouched")
      assert(Files.readString(dirTarget) == "untouched-dir")
      assert(!Files.exists(hiddenName))
    }

  test("acceptCurrent without baseDirectory still refuses symlinks, nested symlink ancestors, and parent traversal"):
    TempWorkspace.withWorkspace("glyphora-reviewer-nobase") { root =>
      val base       = root.resolve("base")
      val outside    = root.resolve("outside.txt")
      val outsideDir = root.resolve("outside-dir")
      Files.createDirectories(base)
      Files.createDirectories(outsideDir)
      Files.writeString(outside, "safe")

      val link            = base.resolve("sym.txt")
      Files.createSymbolicLink(link, outside)
      val dirLink         = base.resolve("linked-dir")
      Files.createSymbolicLink(dirLink, outsideDir)
      val nestedTarget    = dirLink.resolve("sub/fixture.txt")
      val existingSub     = outsideDir.resolve("existing")
      Files.createDirectories(existingSub)
      val existingOutside = existingSub.resolve("fixture.txt")
      Files.writeString(existingOutside, "safe-existing")
      val validNoBase     = base.resolve("ok/fixture.txt")

      val session = GoldenReviewSession(
        IndexedSeq(
          GoldenDiff("sym", link, "old", "bad"),
          GoldenDiff("nested-dir-link", nestedTarget, "old", "bad"),
          GoldenDiff("nested-existing", dirLink.resolve("existing/fixture.txt"), "old", "bad"),
          GoldenDiff("dotdot", base.resolve("../outside.txt"), "old", "bad"),
          GoldenDiff("valid", validNoBase, "old", "good"),
        )
      )
      assert(session.acceptCurrent().isLeft)
      session.next()
      assert(session.acceptCurrent().isLeft)
      session.next()
      assert(session.acceptCurrent().isLeft)
      session.next()
      assert(session.acceptCurrent().isLeft)
      session.next()
      assert(session.acceptCurrent() == Right(()))
      assert(Files.readString(validNoBase) == "good")
      assert(Files.readString(outside) == "safe")
      assert(Files.readString(existingOutside) == "safe-existing")
      assert(!Files.exists(outsideDir.resolve("sub")))
    }

  test("acceptCurrent replaces a hard link atomically without overwriting its linked target"):
    TempWorkspace.withWorkspace("glyphora-reviewer-hardlink") { root =>
      val base    = root.resolve("base")
      val outside = root.resolve("outside.txt")
      Files.createDirectories(base.resolve("golden"))
      Files.writeString(outside, "untouched")

      val hardLink = base.resolve("golden/hard.txt")
      Files.createLink(hardLink, outside)

      val session = GoldenReviewSession(IndexedSeq(GoldenDiff("hard", hardLink, "untouched", "updated")), Some(base))
      assert(session.acceptCurrent() == Right(()))
      assert(Files.readString(hardLink) == "updated")
      assert(Files.readString(outside) == "untouched")
    }

  test("toggleMode switches between SideBySide and Unified and updates rendered diff"):
    TempWorkspace.withWorkspace("glyphora-reviewer-mode") { dir =>
      val diff    = GoldenDiff("panel", dir.resolve("golden/panel.txt"), "same\nold line", "same\nnew line")
      val session = GoldenReviewSession(IndexedSeq(diff), Some(dir))
      assert(session.viewMode == DiffViewMode.SideBySide)

      val sideBuffer = Buffer(Rect(0, 0, 80, 10))
      session.render(sideBuffer.area, sideBuffer)
      val sideText   = BufferAssertions.text(sideBuffer)
      assert(sideText.contains("Golden Review [1/1] panel [PENDING] (SideBySide)"))
      assert(sideText.contains("expected"))
      assert(sideText.contains("actual"))
      assert(sideText.contains("old line"))
      assert(sideText.contains("new line"))
      assert(sideBuffer.get(0, 3).style.fg.contains(Color.Red))
      assert(sideBuffer.get(40, 3).style.fg.contains(Color.Green))

      session.toggleMode()
      assert(session.viewMode == DiffViewMode.Unified)
      val uniBuffer = Buffer(Rect(0, 0, 80, 10))
      session.render(uniBuffer.area, uniBuffer)
      val uniText   = BufferAssertions.text(uniBuffer)
      assert(uniText.contains("(Unified)"))
      assert(uniText.contains("- old line"))
      assert(uniText.contains("+ new line"))
      assert(uniBuffer.get(0, 2).style.fg.contains(Color.Red))
      assert(uniBuffer.get(0, 3).style.fg.contains(Color.Green))
    }

  test("handleEvent quits on q, Esc, Ctrl+C, Interrupt, and EndOfInput"):
    val session = GoldenReviewSession(IndexedSeq.empty)
    assert(!session.handleEvent(Event.Key(KeyEvent.char('q'))))
    assert(!session.handleEvent(Event.Key(KeyEvent.of(KeyCode.Escape))))
    assert(!session.handleEvent(Event.Key(KeyEvent(KeyCode.Char('c'), KeyModifiers.Ctrl))))
    assert(!session.handleEvent(Event.Interrupt))
    assert(!session.handleEvent(Event.EndOfInput))
    assert(session.handleEvent(Event.Key(KeyEvent.char('j'))))
    assert(session.handleEvent(Event.Resize(Size(80, 24))))

  test("render handles empty and tiny rects without throwing"):
    val emptySession = GoldenReviewSession(IndexedSeq.empty)
    for (w, h) <- Seq((0, 0), (1, 1), (4, 1), (5, 2), (10, 3), (40, 6)) do
      val buf = Buffer(Rect(0, 0, w, h))
      emptySession.render(buf.area, buf)

    TempWorkspace.withWorkspace("glyphora-reviewer-tiny") { dir =>
      val diff    = GoldenDiff("unicode", dir.resolve("golden/unicode.txt"), "漢\nab", "字\ncd\nef")
      val session = GoldenReviewSession(IndexedSeq(diff), Some(dir))
      for (w, h) <- Seq((0, 0), (1, 1), (2, 2), (3, 3), (5, 4), (20, 5)) do
        val buf = Buffer(Rect(0, 0, w, h))
        session.render(buf.area, buf)
      session.toggleMode()
      for (w, h) <- Seq((0, 0), (1, 1), (3, 2), (10, 3)) do
        val buf = Buffer(Rect(0, 0, w, h))
        session.render(buf.area, buf)
    }

  test("run drives session end-to-end through HeadlessBackend and Pilot"):
    TempWorkspace.withWorkspace("glyphora-reviewer-pilot") { dir =>
      val diffs   = sampleDiffs(dir)
      diffs.foreach { d =>
        Files.createDirectories(d.fixturePath.getParent)
        Files.writeString(d.fixturePath, d.expected)
      }
      val session = GoldenReviewSession(diffs, Some(dir))
      Pilot.using(Size(80, 12))(backend => session.run(backend).map(_ => ())) { pilot =>
        pilot.waitForIdle()
        assert(pilot.screenText.contains("Golden Review [1/3] first [PENDING] (SideBySide)"))
        assert(pilot.screenText.contains("j/k ↑/↓: nav"))

        pilot.press("a").waitForIdle()
        assert(pilot.screenText.contains("[ACCEPTED]"))
        assert(Files.readString(diffs(0).fixturePath) == diffs(0).actual)

        pilot.press("j", "r").waitForIdle()
        assert(pilot.screenText.contains("Golden Review [2/3] second [REJECTED]"))
        assert(Files.readString(diffs(1).fixturePath) == diffs(1).expected)

        pilot.press("m").waitForIdle()
        assert(pilot.screenText.contains("(Unified)"))

        pilot.press("down").waitForIdle()
        assert(pilot.screenText.contains("Golden Review [3/3] third [PENDING] (Unified)"))

        pilot.press("q")
        assert(pilot.awaitTermination())
      }
      assert(session.summary == ReviewSummary(accepted = 1, rejected = 1, pending = 1))
    }

  private def sampleDiffs(dir: java.nio.file.Path): IndexedSeq[GoldenDiff] =
    IndexedSeq(
      GoldenDiff("first", dir.resolve("golden/first.txt"), "a\nb", "a\nB"),
      GoldenDiff("second", dir.resolve("golden/second.txt"), "x\ny", "x\nY"),
      GoldenDiff("third", dir.resolve("golden/third.txt"), "1\n2", "1\n3"),
    )
