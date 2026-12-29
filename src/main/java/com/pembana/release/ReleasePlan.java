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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Check release inputs and prepare both versions of the changelog before Git signs them. */
public final class ReleasePlan {

	private static final String NUMBER = "(0|[1-9][0-9]*)";
	private static final String VERSION = String.join("[.]", NUMBER, NUMBER, NUMBER);
	private static final Pattern UNRELEASED = Pattern.compile("(?m)^## Unreleased$");
	private static final Pattern NEXT_SECTION = Pattern.compile("(?m)^## ");

	private ReleasePlan() {
	}

	public static void main(String[] args) throws IOException {
		if (args.length != 7) {
			throw new IllegalArgumentException("Expected mode, current, release, next, output, repository URL and previous tag");
		}
		String next = resolveNextSnapshot(args[0], args[1], args[2], args[3]);
		if (args[0].equals("release")) {
			writeChangelog(Files.readString(Path.of("CHANGELOG.md")), args[2], Path.of(args[4]), args[5], args[6]);
			// prepare.sh uses this value for both the POMs and the signed commit.
			System.out.println(next);
		}
	}

	static String resolveNextSnapshot(String mode, String current, String release, String next) {
		check(current.matches(VERSION + "-SNAPSHOT"), "Expected a development snapshot on main");
		if (mode.equals("snapshot")) {
			check(release.isEmpty() && next.isEmpty(), "Leave both version inputs empty for snapshots");
			return "";
		}
		check(mode.equals("release"), "Choose release or snapshot");
		check(release.matches(VERSION + "(-(M|RC)[1-9][0-9]*)?"), "Expected a stable, milestone or RC version");
		String base = release.split("-", 2)[0];
		check(current.equals(base + "-SNAPSHOT"), "Release base must match " + current);
		boolean stable = release.equals(base);
		if (next.isEmpty()) {
			check(!stable, "Stable releases require next-snapshot-version. Choose a snapshot later than " + current);
			return current;
		}
		check(next.matches(VERSION + "-SNAPSHOT"), "Expected next-snapshot-version in the form X.Y.Z-SNAPSHOT");
		int order = compareVersions(next, current);
		check(order > 0 || (order == 0 && !stable), "Choose a later development version");
		return next;
	}

	private static int compareVersions(String next, String current) {
		String[] left = next.split("[.-]");
		String[] right = current.split("[.-]");
		for (int i = 0; i < 3; i++) {
			int order = new java.math.BigInteger(left[i]).compareTo(new java.math.BigInteger(right[i]));
			if (order != 0) {
				return order;
			}
		}
		return 0;
	}

	static void writeChangelog(String text, String version, Path output, String repository, String previous)
			throws IOException {
		Matcher heading = UNRELEASED.matcher(text);
		check(heading.find(), "Missing ## Unreleased section in CHANGELOG.md");
		int start = heading.start();
		int end = heading.end();
		check(!heading.find(), "Only one ## Unreleased section is allowed");
		check(!text.lines().anyMatch(line -> line.equals("## " + version)), "Version already in CHANGELOG.md");
		Matcher following = NEXT_SECTION.matcher(text);
		String body = text.substring(end, following.find(end) ? following.start() : text.length()).strip();
		check(body.lines().anyMatch(line -> !line.isBlank() && !line.startsWith("#")), "Empty ## Unreleased section");
		String tag = "v" + version;
		String tagged = repository + "/blob/" + tag + "/";
		String changes = previous.isEmpty() ? tagged + "CHANGELOG.md" : repository + "/compare/" + previous + "..." + tag;
		String notes = body.replaceAll("(?m)^### [^\\n]+\\s*(?=^### |\\z)", "")
				.replaceAll("(?m)^### ", "## ")
				.replaceAll("\\]\\((?=[a-zA-Z0-9_.-]+/)", Matcher.quoteReplacement("](" + tagged)).strip();
		Files.createDirectories(output);
		Files.writeString(output.resolve("release-notes.md"), notes + "\n\n[Full changelog](" + changes + ")\n");
		String released = "## " + version + text.substring(end);
		Files.writeString(output.resolve("release.md"), text.substring(0, start) + released);
		Files.writeString(output.resolve("snapshot.md"), text.substring(0, end) + "\n\n" + released);
	}

	private static void check(boolean valid, String message) {
		if (!valid) {
			throw new IllegalArgumentException(message);
		}
	}

}
