/*
 * Copyright 2026 Pembana Tools contributors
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipFile;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Verify a signed JReleaser staging repository and print its SHA-256 manifest.
 * Run directly with the JDK 21 source launcher from the Maven project root.
 */
public final class VerifyPublication {

	private static final Path STAGING = Path.of("target/staging-deploy");

	private static final List<String> CHECKSUMS = List.of("md5", "sha1", "sha256", "sha512");

	private final Set<Path> artifacts = new HashSet<>();

	private final Set<Path> metadata = new HashSet<>();

	private final String version;

	private final boolean snapshot;

	private final Path keyring;

	VerifyPublication(String version, Path keyring) {
		this.version = version;
		this.snapshot = version.endsWith("-SNAPSHOT");
		this.keyring = keyring;
	}

	public static void main(String[] args) throws Exception {
		if (args.length != 2 || !args[0].matches("[0-9]+\\.[0-9]+\\.[0-9]+(-(SNAPSHOT|M[1-9][0-9]*|RC[1-9][0-9]*))?")) {
			throw new IllegalArgumentException("Usage: java VerifyPublication.java VERSION ARTIFACTS.properties");
		}
		Path home = Files.createTempDirectory("publication-");
		Path keyring = home.resolve("release.gpg");
		try {
			String key = System.getenv("JRELEASER_GPG_PUBLIC_KEY");
			if (key == null || key.isBlank()) {
				throw new IllegalArgumentException("Set JRELEASER_GPG_PUBLIC_KEY");
			}
			Process gpg = new ProcessBuilder("gpg", "--homedir", home.toString(), "--batch", "--dearmor", "--output",
					keyring.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
			try (var input = gpg.outputWriter()) {
				input.write(key);
			}
			require(gpg.waitFor() == 0, "Cannot read the public signing key");
			new VerifyPublication(args[0], keyring).verify(Path.of(args[1]));
		}
		finally {
			Files.deleteIfExists(keyring);
			Files.delete(home);
		}
	}

	void verify(Path manifest) throws Exception {
		Properties modules = new Properties();
		try (var reader = Files.newBufferedReader(manifest)) {
			modules.load(reader);
		}
		String groupId = modules.getProperty("groupId", "");
		String root = modules.getProperty("root", "");
		require(groupId.matches("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*") && !root.isBlank(),
				"Specify groupId and root in " + manifest);
		Path group = Path.of(groupId.replace('.', '/'));
		modules.remove("groupId");
		modules.remove("root");
		verifyModule(group, root, Path.of("pom.xml"), modules.getProperty(root, ""));
		modules.remove(root);
		for (String module : modules.stringPropertyNames().stream().sorted().toList()) {
			verifyModule(group, module, Path.of(module, "pom.xml"), modules.getProperty(module));
		}
		try (var files = Files.walk(STAGING)) {
			files.filter(Files::isRegularFile).map(STAGING::relativize).forEach(path ->
				require(this.artifacts.contains(path) || this.metadata.contains(path), "Unexpected staged file: " + path));
		}
		if (!this.snapshot) {
			verifyBundle();
		}
	}

	private void verifyModule(Path group, String module, Path source, String suffixes) throws Exception {
		require(module.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*"), "Invalid artifact ID: " + module);
		Path root = group.resolve(module);
		Path directory = root.resolve(this.version);
		checkFile(root.resolve("maven-metadata.xml"), this.metadata,
				this.snapshot ? CHECKSUMS : List.of("md5", "sha1"));
		String fileVersion = this.snapshot ? snapshotVersion(directory) : this.version;
		String prefix = module + "-" + fileVersion;
		Path pom = directory.resolve(prefix + ".pom");
		require(Files.mismatch(STAGING.resolve(pom), source) == -1, "POM differs from the checkout: " + pom);
		verifyArtifact(pom);
		if (suffixes.isBlank()) {
			return;
		}
		for (String suffix : suffixes.strip().split("\\s+")) {
			require(suffix.matches("(-[A-Za-z0-9_.-]+)?\\.jar"), "Invalid JAR suffix: " + suffix);
			verifyArtifact(directory.resolve(prefix + suffix));
		}
	}

	private String snapshotVersion(Path directory) throws Exception {
		Path metadata = directory.resolve("maven-metadata.xml");
		checkFile(metadata, this.metadata, CHECKSUMS);
		DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
		factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
		factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
		var document = factory.newDocumentBuilder().parse(STAGING.resolve(metadata).toFile());
		var values = document.getElementsByTagName("value");
		require(values.getLength() > 0, "Missing snapshot version in " + metadata);
		String value = values.item(0).getTextContent();
		String base = this.version.substring(0, this.version.indexOf("-SNAPSHOT"));
		require(value.startsWith(base + "-") && value.substring(base.length()).matches("-[0-9]{8}\\.[0-9]{6}-[0-9]+"),
				"Invalid snapshot version in " + metadata);
		for (int i = 1; i < values.getLength(); i++) {
			require(value.equals(values.item(i).getTextContent()), "Mixed snapshot versions in " + metadata);
		}
		return value;
	}

	private void verifyArtifact(Path file) throws Exception {
		checkFile(file, this.artifacts, CHECKSUMS);
		Path signature = Path.of(file + ".asc");
		Process verifier = new ProcessBuilder("gpgv", "--keyring", this.keyring.toString(),
				STAGING.resolve(signature).toString(), STAGING.resolve(file).toString()).inheritIO().start();
		require(verifier.waitFor() == 0, "Bad signature for " + file);
		this.artifacts.add(signature);
		System.out.println(Files.readString(STAGING.resolve(file + ".sha256")).strip() + "  " + file);
	}

	private static void checkFile(Path file, Set<Path> expected, List<String> algorithms)
			throws IOException, NoSuchAlgorithmException {
		byte[] bytes = Files.readAllBytes(STAGING.resolve(file));
		require(bytes.length > 0, "Empty file: " + file);
		expected.add(file);
		for (String algorithm : algorithms) {
			Path checksum = Path.of(file + "." + algorithm);
			String digest = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
			require(digest.equals(Files.readString(STAGING.resolve(checksum)).strip()),
					"Incorrect " + algorithm + " for " + file);
			expected.add(checksum);
		}
	}

	private void verifyBundle() throws IOException {
		Path directory = Path.of("target/jreleaser/deploy/mavenCentral/sonatype");
		try (var files = Files.list(directory)) {
			List<Path> bundles = files.filter(path -> path.toString().endsWith("-bundle.zip")).toList();
			require(bundles.size() == 1, "Expected one Central bundle");
			try (ZipFile zip = new ZipFile(bundles.getFirst().toFile())) {
				require(zip.size() == this.artifacts.size(), "Unexpected Central bundle contents");
				for (Path file : this.artifacts) {
					var entry = zip.getEntry(file.toString());
					require(entry != null, "Missing bundle entry: " + file);
					try (var input = zip.getInputStream(entry)) {
						require(Arrays.equals(input.readAllBytes(), Files.readAllBytes(STAGING.resolve(file))),
								"Bundle mismatch for " + file);
					}
				}
			}
		}
	}

	private static void require(boolean condition, String message) {
		if (!condition) {
			throw new IllegalStateException(message);
		}
	}

}
