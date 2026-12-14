package com.bunch.global

import jakarta.persistence.Entity
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.RestController
import java.lang.reflect.GenericArrayType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.nio.file.Files
import java.nio.file.Path

class ArchitectureRuleTest {
    private val mainRoot: Path = Path.of("src/main/kotlin/com/bunch")
    private val kotlinFiles: List<Path> by lazy {
        assertThat(Files.isDirectory(mainRoot)).isTrue()
        Files.walk(mainRoot).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                .sorted()
                .toList()
        }
    }

    @Test
    fun `global does not depend on feature domains`() {
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            val rel = mainRoot.relativize(file)
            if (rel.getName(0).toString() != "global") continue
            for (imp in importsOf(file)) {
                val targetDomain = domainOfImport(imp) ?: continue
                if (targetDomain != "global") {
                    violations += "$rel imports $imp"
                }
            }
        }
        assertThat(violations).isEmpty()
    }

    @Test
    fun `api controllers do not directly depend on repositories or infra`() {
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            val rel = mainRoot.relativize(file)
            if (!isControllerPackageFile(rel)) continue
            for (imp in importsOf(file)) {
                if (imp.startsWith("com.bunch.") && (imp.endsWith("Repository") || imp.contains(".infra."))) {
                    violations += "$rel imports $imp"
                }
            }
        }
        assertThat(violations).isEmpty()
    }

    @Test
    fun `api dtos do not depend on application infra or jpa entities in properties`() {
        val importViolations = mutableListOf<String>()
        for (file in kotlinFiles) {
            val rel = mainRoot.relativize(file)
            if (!isDtoPackageFile(rel)) continue
            for (imp in importsOf(file)) {
                if (imp.startsWith("com.bunch.") && (imp.contains(".application.") || imp.contains(".infra."))) {
                    importViolations += "$rel imports $imp"
                }
            }
        }
        assertThat(importViolations).isEmpty()

        val resolver = PathMatchingResourcePatternResolver()
        val resources = resolver.getResources("classpath*:com/bunch/*/api/dto/**/*.class")
        assertThat(resources).isNotEmpty()
        val classLoader = Thread.currentThread().contextClassLoader
        val entityPropViolations = mutableListOf<String>()
        for (resource in resources) {
            val path = resource.url.toString()
            val marker = "com/bunch/"
            val start = path.indexOf(marker)
            if (start < 0) continue
            val className = path.substring(start)
                .removeSuffix(".class")
                .replace('/', '.')
            if (className.endsWith("\$Companion") || className.contains("\$\$")) continue
            val clazz = Class.forName(className, false, classLoader)
            for (field in clazz.declaredFields) {
                if (field.isSynthetic) continue
                if (containsEntityType(field.genericType)) {
                    entityPropViolations += "${clazz.name}.${field.name}: ${field.genericType.typeName}"
                }
            }
        }
        assertThat(entityPropViolations).isEmpty()
    }

    @Test
    fun `domain layer does not depend on api application or infra`() {
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            val rel = mainRoot.relativize(file)
            if (rel.nameCount < 3 || rel.getName(1).toString() != "domain") continue
            for (imp in importsOf(file)) {
                if (!imp.startsWith("com.bunch.")) continue
                if (imp.contains(".api.") || imp.contains(".application.") || imp.contains(".infra.")) {
                    violations += "$rel imports $imp"
                }
            }
        }
        assertThat(violations).isEmpty()
    }

    @Test
    fun `app domains other than feed and admin do not depend on feed`() {
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            val rel = mainRoot.relativize(file)
            val domain = rel.getName(0).toString()
            if (domain == "feed" || domain == "admin") continue
            for (imp in importsOf(file)) {
                if (imp.startsWith("com.bunch.feed.")) {
                    violations += "$rel imports $imp"
                }
            }
        }
        assertThat(violations).isEmpty()
    }

    @Test
    fun `non-admin domains do not depend on admin`() {
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            val rel = mainRoot.relativize(file)
            val domain = rel.getName(0).toString()
            if (domain == "admin") continue
            for (imp in importsOf(file)) {
                if (imp.startsWith("com.bunch.admin.")) {
                    violations += "$rel imports $imp"
                }
            }
        }
        assertThat(violations).isEmpty()
    }

    @Test
    fun `domains do not import another domain infra package`() {
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            val rel = mainRoot.relativize(file)
            val domain = rel.getName(0).toString()
            for (imp in importsOf(file)) {
                val targetDomain = domainOfImport(imp) ?: continue
                if (imp.contains(".infra.") && targetDomain != domain && targetDomain != "global") {
                    violations += "$rel imports foreign infra $imp"
                }
            }
        }
        assertThat(violations).isEmpty()
    }

    @Test
    fun `all classes in api package outside dto and support are controllers`() {
        val resolver = PathMatchingResourcePatternResolver()
        val resources = resolver.getResources("classpath*:com/bunch/*/api/*.class")
        assertThat(resources).isNotEmpty()
        val classLoader = Thread.currentThread().contextClassLoader
        val violations = mutableListOf<String>()
        for (resource in resources) {
            val path = resource.url.toString()
            val marker = "com/bunch/"
            val start = path.indexOf(marker)
            if (start < 0) continue
            val className = path.substring(start)
                .removeSuffix(".class")
                .replace('/', '.')
            if (className.contains('$')) continue
            val clazz = Class.forName(className, false, classLoader)
            if (clazz.getAnnotation(Metadata::class.java)?.kind == 2) continue
            val isController = clazz.isAnnotationPresent(RestController::class.java) ||
                clazz.isAnnotationPresent(Controller::class.java)
            if (!isController) {
                violations += className
            }
        }
        assertThat(violations).isEmpty()
    }

    private fun isControllerPackageFile(rel: Path): Boolean =
        rel.nameCount == 3 && rel.getName(1).toString() == "api"

    private fun isDtoPackageFile(rel: Path): Boolean =
        rel.nameCount >= 4 && rel.getName(1).toString() == "api" && rel.getName(2).toString() == "dto"

    private fun importsOf(file: Path): List<String> =
        Files.readAllLines(file).mapNotNull { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("import ")) return@mapNotNull null
            trimmed.removePrefix("import ").substringBefore(" as ").trim()
        }

    private fun domainOfImport(imp: String): String? {
        if (!imp.startsWith("com.bunch.")) return null
        val rest = imp.removePrefix("com.bunch.")
        val first = rest.substringBefore('.')
        return first.takeIf { it.isNotEmpty() && !first[0].isUpperCase() }
    }

    private fun containsEntityType(type: Type?): Boolean = when (type) {
        null -> false
        is Class<*> -> type.isAnnotationPresent(Entity::class.java)
        is ParameterizedType -> containsEntityType(type.rawType) || type.actualTypeArguments.any(::containsEntityType)
        is GenericArrayType -> containsEntityType(type.genericComponentType)
        is WildcardType -> type.upperBounds.any(::containsEntityType) || type.lowerBounds.any(::containsEntityType)
        else -> false
    }
}
