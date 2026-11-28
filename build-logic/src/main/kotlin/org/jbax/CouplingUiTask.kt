package org.jbax

import com.sun.net.httpserver.*
import groovy.json.*
import org.gradle.api.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.view.*
import java.io.*
import java.net.*

/// Serves the generated coupling viewer over a loopback HTTP server.
abstract class CouplingUiTask : DefaultTask() {
	@get:Internal lateinit var rootDir: File
	@get:Input var port: String = ""

	@Option(option = "port", description = "Loopback HTTP port; 0 picks a free port.")
	fun setPortOption(value: String) { port = value }

	@TaskAction
	fun serve() {
		val rawPort = port.trim()
		if (rawPort.isEmpty()) {
			throw GradleException(
				"Missing required setting '${ReactorConfig.KEY_COUPLING_UI_PORT}' for couplingUi. " +
					"Configure it in gradle/reactor.properties (e.g. ${ReactorConfig.KEY_COUPLING_UI_PORT}=8080) or pass --port=<N> / -P${ReactorConfig.KEY_COUPLING_UI_PORT}=<N>."
			)
		}
		val parsedPort = rawPort.toIntOrNull()
			?: throw GradleException("Invalid coupling UI port '$rawPort'; expected an integer between 0 and 65535.")
		if (parsedPort !in 0..65535) {
			throw GradleException("Invalid coupling UI port '$rawPort'; expected an integer between 0 and 65535.")
		}
		val report = File(rootDir, CouplingReportTask.REPORT_DIR)
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", parsedPort), 0)
		server.createContext("/") { exchange -> handle(exchange, report) }
		server.start()
		println("Coupling viewer: http://127.0.0.1:${server.address.port}/${CouplingReportTask.VIEWER_FILE}")
		println("Press Ctrl-C to stop.")
		Thread.currentThread().join()
	}

	private fun parseJsonBody(exchange: HttpExchange): Map<*, *> {
		val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText().trim()
		return if (body.isEmpty()) emptyMap<Any, Any>() else (JsonSlurper().parseText(body) as? Map<*, *>).orEmpty()
	}

	private fun handle(exchange: HttpExchange, report: File) {
		val path = exchange.requestURI.path
		try {
			if (exchange.requestMethod == "POST" && (path == "/api/ignore" || path == "/api/run")) {
				val payload = parseJsonBody(exchange)
				if (path == "/api/ignore") {
					val entry = payload["entry"]?.toString()?.trim().orEmpty()
					if (entry.isNotBlank()) {
						val ignoredFile = File(report, CouplingReportTask.IGNORED_FILE)
						val existing = if (ignoredFile.isFile) ignoredFile.readLines().map { it.trim() }.toSet() else emptySet()
						if (entry !in existing) ignoredFile.appendText(entry + "\n")
					}
				}
				runAnalysis(
					weak = payload["max_weak_types"]?.toString()?.takeIf { it.isNotBlank() } ?: "3",
					consumers = payload["max_consumers"]?.toString()?.takeIf { it.isNotBlank() } ?: "1",
					keywords = payload["base_keywords"]?.toString()?.takeIf { it.isNotBlank() }
				)
				respond(exchange, 200, "application/json", """{"status":"ok"}""")
			} else {
				val relative = URLDecoder.decode(path.removePrefix("/"), Charsets.UTF_8).ifBlank { CouplingReportTask.VIEWER_FILE }
				val file = File(report, relative).canonicalFile
				if (!file.toPath().startsWith(report.canonicalFile.toPath()) || !file.isFile) {
					respond(exchange, 404, "text/plain", "not found")
				} else {
					respond(exchange, 200, mime(file.name), file.readBytes())
				}
			}
		} catch (e: Exception) {
			respond(exchange, 500, "text/plain", e.message ?: "error")
		}
	}

	private fun runAnalysis(weak: String, consumers: String, keywords: String?) {
		val command = buildList {
			add(ViewSupport.wrapperFile(rootDir).path)
			add("-p"); add(rootDir.path)
			add("--console=plain"); add("analyzeCoupling")
			add("--max-weak-types=$weak")
			add("--max-consumers=$consumers")
			if (!keywords.isNullOrBlank()) add("--base-keywords=$keywords")
		}
		val exitCode = ProcessBuilder(command).directory(rootDir).inheritIO().start().waitFor()
		if (exitCode != 0) throw GradleException("analyzeCoupling failed with exit code $exitCode")
	}

	private fun respond(exchange: HttpExchange, status: Int, type: String, body: String) =
		respond(exchange, status, type, body.toByteArray())

	private fun respond(exchange: HttpExchange, status: Int, type: String, body: ByteArray) {
		exchange.responseHeaders.add("Content-Type", type)
		exchange.sendResponseHeaders(status, body.size.toLong())
		exchange.responseBody.use { it.write(body) }
	}

	private fun mime(name: String) = when (name.substringAfterLast('.')) {
		"html" -> "text/html; charset=utf-8"
		"js" -> "application/javascript; charset=utf-8"
		"css" -> "text/css; charset=utf-8"
		"json" -> "application/json"
		"dot" -> "text/vnd.graphviz"
		else -> "application/octet-stream"
	}
}
