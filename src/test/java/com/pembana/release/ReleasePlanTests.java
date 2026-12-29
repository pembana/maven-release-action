/*
 * Copyright 2026 Pembana Maven Release Action contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.pembana.release;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReleasePlanTests {

	private static final String CURRENT = "1.9.0-SNAPSHOT";
	private static final String URL = "https://github.com/owner/repo";

	@TempDir
	Path output;

	@Test
	void acceptsOnlyExplicitPublicationModes() {
		assertEquals("", ReleasePlan.resolveNextSnapshot("snapshot", CURRENT, "", ""));
		assertEquals("1.10.0-SNAPSHOT", ReleasePlan.resolveNextSnapshot("release", CURRENT, "1.9.0", "1.10.0-SNAPSHOT"));
		assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolveNextSnapshot("", CURRENT, "", ""));
		assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolveNextSnapshot("snapshot", "1.9.0", "", ""));
		assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolveNextSnapshot("snapshot", CURRENT, "1.9.0", ""));
		assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolveNextSnapshot("snapshot", CURRENT, "", CURRENT));
	}

	@ParameterizedTest
	@ValueSource(strings = {"1.9.0-M1", "1.9.0-RC2"})
	void prereleaseDefaultsToCurrentSnapshotAndHonorsAnExplicitOverride(String release) {
		assertEquals(CURRENT, ReleasePlan.resolveNextSnapshot("release", CURRENT, release, ""));
		assertEquals(CURRENT, ReleasePlan.resolveNextSnapshot("release", CURRENT, release, CURRENT));
		assertEquals("2.0.0-SNAPSHOT", ReleasePlan.resolveNextSnapshot("release", CURRENT, release, "2.0.0-SNAPSHOT"));
		assertThrows(IllegalArgumentException.class,
				() -> ReleasePlan.resolveNextSnapshot("release", CURRENT, release, "1.8.0-SNAPSHOT"));
		assertThrows(IllegalArgumentException.class,
				() -> ReleasePlan.resolveNextSnapshot("release", CURRENT, release, "invalid"));
	}

	@Test
	void blankNextVersionStillRequiresAMatchingReleaseBase() {
		assertThrows(IllegalArgumentException.class,
				() -> ReleasePlan.resolveNextSnapshot("release", CURRENT, "1.8.0-M1", ""));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "1.9", "01.9.0", "1.9.0-M0", "1.9.0-M01", "1.9.0-RC", "1.8.0", CURRENT, "1.9.0\n"})
	void rejectsInvalidOrMismatchedRelease(String version) {
		assertThrows(IllegalArgumentException.class,
				() -> ReleasePlan.resolveNextSnapshot("release", CURRENT, version, "2.0.0-SNAPSHOT"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "1.9.1", "1.8.0-SNAPSHOT", CURRENT, "1.09.1-SNAPSHOT"})
	void stableReleaseRequiresALaterDevelopmentVersion(String next) {
		assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolveNextSnapshot("release", CURRENT, "1.9.0", next));
	}

	@Test
	void preservesHistoryAndMakesTaggedLinksForNotesOnly() throws IOException {
		String body = "Summary\n\n### Empty\n\n### Added\n\n- [Details](docs/guide.md#test) [Site](https://example.org)\n\n### Empty";
		String history = "\n\n## 1.8.0\n\nPrevious change\n";
		String text = "# History\n\n## Unreleased\n\n" + body + history;
		ReleasePlan.writeChangelog(text, "1.9.0", output, URL, "v1.8.0");
		assertEquals(text.replace("## Unreleased", "## 1.9.0"), Files.readString(output.resolve("release.md")));
		assertEquals(text.replace("## Unreleased", "## Unreleased\n\n## 1.9.0"),
				Files.readString(output.resolve("snapshot.md")));
		assertEquals("Summary\n\n## Added\n\n- [Details](" + URL + "/blob/v1.9.0/docs/guide.md#test)"
				+ " [Site](https://example.org)\n\n[Full changelog](" + URL + "/compare/v1.8.0...v1.9.0)\n",
				Files.readString(output.resolve("release-notes.md")));
	}

	@Test
	void linksFirstReleaseToTaggedChangelog() throws IOException {
		ReleasePlan.writeChangelog("## Unreleased\n\nFirst version\n", "1.0.0", output, URL, "");
		assertTrue(Files.readString(output.resolve("release-notes.md")).contains(URL + "/blob/v1.0.0/CHANGELOG.md"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "## 1.8.0\nOld", "## Unreleased\n\n### Empty\n\n## 1.8.0\nOld",
			"## Unreleased\nChange\n## Unreleased", "## Unreleased\nChange\n## 1.9.0\nPrevious"})
	void rejectsUnusableChangelogs(String text) {
		assertThrows(IllegalArgumentException.class,
				() -> ReleasePlan.writeChangelog(text, "1.9.0", output, URL, ""));
	}

}
