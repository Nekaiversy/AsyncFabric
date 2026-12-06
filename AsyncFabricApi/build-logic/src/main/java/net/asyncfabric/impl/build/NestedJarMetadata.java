/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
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

package net.asyncfabric.impl.build;

import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.inject.Inject;

import groovy.json.JsonOutput;
import groovy.json.JsonSlurper;
import net.fabricmc.loom.util.ZipReprocessorUtil;
import org.gradle.api.Action;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.jvm.tasks.Jar;
import org.gradle.work.DisableCachingByDefault;
import org.gradle.workers.WorkerExecutor;

/** Keeps AsyncFabric's runtime metadata aligned with Loom's generated nesting metadata. */
public final class NestedJarMetadata {
	private NestedJarMetadata() {
	}

	/** Call after {@code loom.nestJars} so synchronization follows Loom's action. */
	public static void configure(Project project, TaskProvider<? extends Jar> jar, String validationName) {
		jar.configure(task -> task.doLast(project.getObjects().newInstance(SyncAction.class)));
		TaskProvider<ValidateTask> validation = project.getTasks().register(validationName, ValidateTask.class, task -> {
			task.setGroup("verification");
			task.getArchiveFile().set(jar.flatMap(Jar::getArchiveFile));
		});
		project.getTasks().named("check").configure(task -> task.dependsOn(validation));
	}

	public abstract static class SyncAction implements Action<Task>, Serializable {
		@Inject
		protected abstract WorkerExecutor getWorkerExecutor();

		@Override
		public void execute(Task task) {
			// Loom nests through an asynchronous worker; doLast ordering alone is insufficient.
			getWorkerExecutor().await();
			Path archive = ((Jar) task).getArchiveFile().get().getAsFile().toPath();

			try {
				Map<String, Object> legacy;

				try (ZipFile zip = new ZipFile(archive.toFile())) {
					legacy = readManifest(zip, "fabric.mod.json");
				}

				ZipReprocessorUtil.transformZipEntry(archive, "asyncfabric.mod.json", bytes -> {
					Map<String, Object> runtime = parseManifest(new String(bytes, StandardCharsets.UTF_8));

					if (legacy.containsKey("jars")) {
						runtime.put("jars", legacy.get("jars"));
					} else {
						runtime.remove("jars");
					}

					return JsonOutput.toJson(runtime).getBytes(StandardCharsets.UTF_8);
				});
				validate(archive.toFile());
			} catch (IOException e) {
				throw new GradleException("Could not synchronize nested metadata in " + archive, e);
			}
		}
	}

	@DisableCachingByDefault(because = "Validates the current archive without producing output")
	public abstract static class ValidateTask extends DefaultTask {
		@InputFile
		@PathSensitive(PathSensitivity.NONE)
		public abstract RegularFileProperty getArchiveFile();

		@TaskAction
		public void validateArchive() throws IOException {
			validate(getArchiveFile().get().getAsFile());
		}
	}

	private static void validate(File archive) throws IOException {
		try (ZipFile zip = new ZipFile(archive)) {
			Map<String, Object> runtime = readManifest(zip, "asyncfabric.mod.json");
			Map<String, Object> legacy = readManifest(zip, "fabric.mod.json");
			Object runtimeJars = runtime.getOrDefault("jars", List.of());
			Object legacyJars = legacy.getOrDefault("jars", List.of());

			if (!runtimeJars.equals(legacyJars) || !(runtimeJars instanceof List<?> jars)) {
				throw new GradleException("Nested manifest lists disagree in " + archive);
			}

			Set<String> declared = new HashSet<>();

			for (Object value : jars) {
				if (!(value instanceof Map<?, ?> entry) || !(entry.get("file") instanceof String file) || !declared.add(file)) {
					throw new GradleException("Invalid or duplicate nested jar entry in " + archive + ": " + value);
				}
			}

			Set<String> packaged = new HashSet<>();
			zip.stream().map(ZipEntry::getName)
					.filter(name -> name.startsWith("META-INF/jars/") && name.endsWith(".jar"))
					.forEach(packaged::add);

			if (!declared.equals(packaged)) {
				throw new GradleException("Nested manifest entries do not match packaged jars in " + archive
						+ "; declared=" + declared + "; packaged=" + packaged);
			}
		}
	}

	private static Map<String, Object> readManifest(ZipFile zip, String name) throws IOException {
		ZipEntry entry = zip.getEntry(name);

		if (entry == null) throw new GradleException("Missing " + name + " in " + zip.getName());

		try (var stream = zip.getInputStream(entry)) {
			return parseManifest(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> parseManifest(String text) {
		return (Map<String, Object>) new JsonSlurper().parseText(text);
	}
}
