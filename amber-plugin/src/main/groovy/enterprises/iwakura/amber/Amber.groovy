package enterprises.iwakura.amber

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ResolvedDependency
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.provider.HasMultipleValues
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Jar

/**
 * Configuration extension for the Amber plugin.
 * Provides settings to customize how Amber handles dependencies.
 */
class AmberExtension {
    /**
     * Directory where Amber will store library files.
     * This is relative to the project directory.
     * <p></p>
     * Default: <code>amber-lib</code>
     */
    String libraryDir = 'amber-lib'
}

/**
 * Amber manifest generation task.
 */
class AmberManifestTask extends DefaultTask {

    @Internal
    def amberConfigurationInternal

    @Internal
    def amberExtensionInternal

    @Input
    String targetJarTaskNameInternal

    @OutputFile
    File getOutputManifestFile() {
        return new File(getProject().buildDir, "tmp/amber/${targetJarTaskNameInternal}Manifest.properties")
    }

    @Input
    Map<String, String> getManifestAttributes() {
        Jar jarTask = getProject().tasks.getByName(targetJarTaskNameInternal) as Jar

        // Directly get all resolved artifacts (including transitive dependencies)
        def allDependencies = project.configurations.amber.resolvedConfiguration.resolvedArtifacts.collect { artifact ->
            def id = artifact.moduleVersion.id
            [group: id.group, name: id.name, version: id.version]
        }

        // Dependency => notation
        def amberDependencies = allDependencies.collect { dep ->
            "${dep.group}:${dep.name}:${dep.version}"
        }.join(',')

        // Collect amber Class-Path entries
        def originalClassPath = [:]
        def amberClassPath = allDependencies.collect { dep ->
            "${amberExtensionInternal.libraryDir}/${dep.name}-${dep.version}.jar"
        }.join(' ')

        // Combine Class-Path entries, if found in the original manifest
        if (jarTask.manifest.hasProperty('inheritMergeSpecs') && jarTask.manifest.inheritMergeSpecs && !jarTask.manifest.inheritMergeSpecs.isEmpty()) {
            // Support for shadowJar's inheritMergeSpecs
            jarTask.manifest.inheritMergeSpecs.each { spec ->
                spec.mergePaths.each { path ->
                    originalClassPath.putAll(path.attributes)
                }
            }
        } else {
            // Fallback to direct attributes
            originalClassPath.putAll(jarTask.manifest.attributes)
        }

        // Get existing Class-Path, if any
        def existingClassPath = originalClassPath.get('Class-Path') ?: ''

        // Combine them together
        def combinedClassPath = existingClassPath
        if (amberClassPath) {
            if (existingClassPath) {
                combinedClassPath += ' ' + amberClassPath
            } else {
                combinedClassPath = amberClassPath
            }
        }

        // Collect maven repositories
        def mavenRepos = getProject().repositories.findAll { it instanceof MavenArtifactRepository }
                .collect { MavenArtifactRepository repo -> repo.url.toString() }
                .join(',')

        return [
                'Amber-Directory': amberExtensionInternal.libraryDir ?: 'amber-lib',
                'Amber-Dependencies': amberDependencies ?: '',
                'Amber-Maven-Repositories': mavenRepos ?: '',
                'Class-Path': combinedClassPath ?: ''
        ]
    }

    // Helper method to recursively collect runtime dependencies
    private void collectRuntimeDependencies(ResolvedDependency dependency, Set<ResolvedDependency> result) {
        dependency.children.each { child ->
            // Check if this is a runtime dependency (could be refined with configuration filter if needed)
            if (!result.contains(child)) {
                result.add(child)
                collectRuntimeDependencies(child, result)
            }
        }
    }

    @TaskAction
    void generateManifest() {
        logger.lifecycle("[>] Generating Amber manifest")

        Jar jarTask = getProject().tasks.getByName(targetJarTaskNameInternal) as Jar
        def amberAttributes = getManifestAttributes()
        def outputFile = getOutputManifestFile()

        logger.lifecycle("[+] Amber-Dependencies: ${amberAttributes['Amber-Dependencies']}")
        logger.lifecycle("[+] Amber-Maven-Repositories: ${amberAttributes['Amber-Maven-Repositories']}")
        logger.lifecycle("[+] Class-Path: ${amberAttributes['Class-Path']}")

        // Create output file, so this task can be UP-TO-DATE if no changes occur
        outputFile.parentFile.mkdirs()
        Properties props = new Properties()
        props.putAll(amberAttributes)
        outputFile.withOutputStream { outputStream ->
            props.store(outputStream, "Amber manifest properties for ${targetJarTaskNameInternal}")
        }

        // Merge attributes into the jar task's manifest
        jarTask.manifest {
            attributes(amberAttributes)
        }
    }

}

/**
 * Amber plugin
 * <p></p>
 * Jar tasks:
 * <ul>
 *     <li><code>jar</code> - normal jar, untouched by Amber</li>
 *     <li><code>amberJar</code> - implementation dependencies shadowed into the jar, Amber dependencies written into
 *     the MANIFEST.MF and downloaded by Amber at runtime</li>
 *     <li><code>shadowJar</code> - normal fat jar, Amber dependencies are shadowed into the jar as well</li>
 * </ul>
 */
class Amber implements Plugin<Project> {

    static final String AMBER_JAR_TASK_NAME = 'amberJar'
    static final List<String> SHADOW_PLUGIN_IDS = ['com.github.johnrengelman.shadow', 'com.gradleup.shadow']
    static final String SHADOW_JAR_CLASS = 'com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar'
    static final List<String> SHADOW_EXCLUDES = ['META-INF/INDEX.LIST', 'META-INF/*.SF', 'META-INF/*.DSA', 'META-INF/*.RSA', 'module-info.class']

    @Override
    void apply(Project project) {
        def amberExtension = project.extensions.create('amber', AmberExtension)
        def amberConfiguration = project.configurations.create('amber')

        // Make sure the configuration is included in the compilation classpath
        project.configurations.compileClasspath.extendsFrom amberConfiguration

        // Dependency handler for 'amber' configuration
        project.ext.amber = { dependencyNotation ->
            project.dependencies.add('amber', dependencyNotation)
        }

        // If the Shadow plugin is present, amberJar is a ShadowJar task and shadowJar bundles amber dependencies too
        SHADOW_PLUGIN_IDS.each { pluginId ->
            project.pluginManager.withPlugin(pluginId) {
                configureShadow(project, pluginId, amberConfiguration)
            }
        }

        project.afterEvaluate {
            // Without the Shadow plugin, fall back to a plain fat Jar task
            if (!project.tasks.names.contains(AMBER_JAR_TASK_NAME)) {
                registerFallbackAmberJar(project)
            }

            // Create a dedicated task for adding amber manifest attributes to amberJar
            Jar amberJarTask = project.tasks.getByName(AMBER_JAR_TASK_NAME) as Jar
            def manifestTask = project.tasks.create("generate${AMBER_JAR_TASK_NAME.capitalize()}AmberManifest", AmberManifestTask) {
                amberConfigurationInternal = amberConfiguration
                amberExtensionInternal = amberExtension
                targetJarTaskNameInternal = AMBER_JAR_TASK_NAME
                group = 'amber'
                description = "Generates Amber manifest attributes for ${AMBER_JAR_TASK_NAME}"
            }
            amberJarTask.dependsOn(manifestTask)
            amberJarTask.inputs.file(manifestTask.outputManifestFile)

            // Apply the amber manifest attributes. This is needed
            // in case of UP-TO-DATE skip of the amber manifest task.
            amberJarTask.doFirst {
                Properties props = new Properties()
                manifestTask.outputManifestFile.withInputStream { stream ->
                    props.load(stream)
                }
                manifest.attributes(props as Map)
            }
        }
    }

    /**
     * Registers amberJar as a ShadowJar task (implementation only) and adds amber dependencies to shadowJar.
     */
    private static void configureShadow(Project project, String pluginId, def amberConfiguration) {
        if (project.tasks.names.contains(AMBER_JAR_TASK_NAME)) {
            // Already configured by the other shadow plugin id
            return
        }

        Class shadowJarClass = project.plugins.findPlugin(pluginId).class.classLoader.loadClass(SHADOW_JAR_CLASS)
        def runtimeClasspath = project.configurations.runtimeClasspath

        project.tasks.register(AMBER_JAR_TASK_NAME, shadowJarClass) { task ->
            task.group = 'amber'
            task.description = 'Assembles a jar with implementation dependencies shadowed and Amber dependencies downloaded at runtime.'
            task.archiveClassifier.set('amber')
            task.manifest.inheritFrom(project.tasks.jar.manifest)
            task.from(project.sourceSets.main.output)
            setShadowConfigurations(task, [runtimeClasspath])
            task.exclude(SHADOW_EXCLUDES)
        }

        // shadowJar produces a normal fat jar, including amber dependencies
        project.tasks.named('shadowJar') { task ->
            def current = task.configurations
            if (current instanceof HasMultipleValues) {
                current.add(amberConfiguration)
            } else {
                setShadowConfigurations(task, (current ?: []) + [amberConfiguration])
            }
        }
    }

    /**
     * Sets ShadowJar's configurations, supporting both the List (Shadow 8.x) and Property (newer) API.
     */
    private static void setShadowConfigurations(def task, List configurations) {
        def current = task.configurations
        if (current instanceof HasMultipleValues) {
            current.set(configurations)
        } else {
            task.configurations = configurations
        }
    }

    /**
     * Registers amberJar as a plain fat Jar task, used when the Shadow plugin is not applied.
     */
    private static void registerFallbackAmberJar(Project project) {
        def runtimeClasspath = project.configurations.runtimeClasspath
        Jar jarTask = project.tasks.jar as Jar

        project.tasks.register(AMBER_JAR_TASK_NAME, Jar) { Jar task ->
            task.group = 'amber'
            task.description = 'Assembles a jar with implementation dependencies bundled and Amber dependencies downloaded at runtime.'
            task.archiveClassifier.set('amber')
            task.manifest.attributes(jarTask.manifest.attributes)
            task.from(project.sourceSets.main.output)
            task.dependsOn(runtimeClasspath)
            task.from({ runtimeClasspath.collect { it.isDirectory() ? it : project.zipTree(it) } }) {
                exclude(SHADOW_EXCLUDES)
            }
            task.duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        }
    }
}