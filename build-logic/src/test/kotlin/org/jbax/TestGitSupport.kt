package org.jbax

import java.io.*

/// Shared Git test helpers backed by [GitRepo] to eliminate duplicated ProcessBuilder boilerplate across tests.
internal fun File.gitInitAndCommit(message: String = "fixture", branch: String? = null): GitRepo {
	val repo = GitRepo(this)
	if (branch != null) repo.run("init", "-q", "-b", branch) else repo.run("init", "-q")
	repo.commitAll(message)
	return repo
}

internal fun GitRepo.commitAll(message: String) {
	run("add", ".")
	run("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "-qm", message)
}

internal fun GitRepo.commitFile(path: String, content: String, message: String = path) {
	File(dir, path).apply { parentFile?.mkdirs(); writeText(content) }
	commitAll(message)
}
