package com.example.movetasker.service

import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.util.RuleExecutor
import java.io.File

internal data class WatchedRule(val rule: RuleEntity, val sourceIdentity: String)

/** Owns one physical observer per canonical directory. A directory can serve several rules and
 * can also watch a path component for a root which has been moved away or does not exist yet. */
internal class RuleDirectoryWatches(
    private val observe: (File, (Int, String?) -> Unit) -> AutoCloseable,
    private val onFile: (WatchedRule, Int, String) -> Unit,
    private val onInvalidate: (WatchedRule, String) -> Unit
) : AutoCloseable {
    private class Tree(val watch: WatchedRule) {
        val root = File(watch.sourceIdentity)
        val directories = mutableSetOf<File>()
        val recursive get() = watch.rule.includeSubfolders
    }

    private class Directory(val path: File) {
        lateinit var observer: AutoCloseable
        val members = mutableSetOf<Tree>()
        val rootComponents = mutableMapOf<Tree, String>()
    }

    private val trees = mutableMapOf<WatchedRule, Tree>()
    private val directories = mutableMapOf<File, Directory>()
    private var closed = false

    @Synchronized
    fun replace(rules: Set<WatchedRule>) {
        if (closed) return
        for (removed in trees.keys - rules) {
            val tree = trees.remove(removed) ?: continue
            onInvalidate(removed, "")
            for (dir in directories.values.toList()) {
                dir.members.remove(tree)
                dir.rootComponents.remove(tree)
                if (dir.members.isEmpty() && dir.rootComponents.isEmpty()) stop(dir)
            }
        }
        for (rule in rules) {
            if (rule !in trees) {
                val tree = Tree(rule)
                trees[rule] = tree
                attachRoot(tree)
            }
        }
    }

    private fun directory(path: File): Directory? {
        directories[path]?.let { return it }
        if (!path.isDirectory || !path.canRead() ||
            FileWatchEventHelper.canonicalPathOrAbsolute(path) != path.path
        ) return null
        val dir = Directory(path)
        dir.observer = try {
            observe(path) { event, name -> dispatch(dir, event, name) }
        } catch (_: SecurityException) {
            return null
        }
        directories[path] = dir
        return dir
    }

    private fun attachRoot(tree: Tree) {
        // Watch each existing parent before inspecting its child. These subscriptions match
        // only that child's directory events and never enumerate the parent's files.
        val components = generateSequence(tree.root) { it.parentFile }.toList().asReversed()
        for (child in components) {
            val parent = child.parentFile ?: continue
            directory(parent)?.rootComponents?.set(tree, child.name)
        }
        attachBranch(tree, tree.root)
    }

    private fun attachBranch(tree: Tree, branch: File) {
        val depth = if (branch == tree.root) 0 else branch.relativeTo(tree.root).toPath().nameCount
        if (depth > RuleExecutor.MAX_DEPTH || (!tree.recursive && depth > 0) ||
            tree.directories.size >= FileWatchEventHelper.MAX_OBSERVERS_PER_RULE ||
            !branch.isDirectory || FileWatchEventHelper.canonicalPathOrAbsolute(branch) != branch.path
        ) return
        val branchObserver = directory(branch) ?: return
        branchObserver.members.add(tree)
        tree.directories.add(branch)
        if (!tree.recursive || depth == RuleExecutor.MAX_DEPTH) return
        val found = FileWatchEventHelper.collectWatchableDirectories(
            rootDir = branch,
            includeSubfolders = tree.recursive,
            maxDepth = RuleExecutor.MAX_DEPTH - depth,
            alreadyWatchedCanonicalPaths = tree.directories.mapTo(mutableSetOf()) { it.path }
        )
        for (path in found) {
            val dir = directory(path) ?: continue
            dir.members.add(tree)
            tree.directories.add(path)
        }
    }

    @Synchronized
    private fun dispatch(dir: Directory, event: Int, name: String?) {
        // A callback from a displaced inode can arrive after its replacement has been attached.
        if (directories[dir.path] !== dir) return
        if (event and (FileWatchEventHelper.MOVE_SELF or FileWatchEventHelper.DELETE_SELF) != 0) {
            refreshBranch(dir.path, attach = false)
            return
        }
        if (name == null || !RuleExecutor.isSafeEntryName(name)) return
        if (event and FileWatchEventHelper.ISDIR != 0) {
            val child = File(dir.path, name)
            if (dir.rootComponents.containsValue(name) || dir.members.any { it.recursive } ||
                child in directories
            ) refreshBranch(child, attach = FileWatchEventHelper.isSubdirEvent(event))
            return
        }
        for (tree in dir.members) {
            val relative = File(dir.path, name).relativeTo(tree.root).invariantSeparatorsPath
            onFile(tree.watch, event, relative)
        }
    }

    private fun refreshBranch(branch: File, attach: Boolean) {
        val affected = mutableSetOf<Tree>()
        branch.parentFile?.let(directories::get)?.let { parent ->
            parent.members.filterTo(affected) { it.recursive }
            parent.rootComponents.forEach { (tree, child) -> if (child == branch.name) affected.add(tree) }
        }
        // Detach all subscribers before installing an observer on the replacement inode.
        val removed = directories.values.filter { it.path.toPath().startsWith(branch.toPath()) }
        for (dir in removed) {
            for (tree in dir.members) tree.directories.remove(dir.path)
            affected.addAll(dir.members)
            affected.addAll(dir.rootComponents.keys)
            stop(dir)
        }
        for (tree in affected) {
            if (tree.root.toPath().startsWith(branch.toPath())) {
                onInvalidate(tree.watch, "")
                // The replacement may already exist while its predecessor's removal event is
                // being delivered. Attach once, on the parent's subsequent CREATE/MOVED_TO.
                if (attach) attachRoot(tree)
            } else {
                val relative = branch.relativeTo(tree.root).invariantSeparatorsPath
                onInvalidate(tree.watch, relative)
                if (attach) attachBranch(tree, branch)
            }
        }
    }

    private fun stop(dir: Directory) {
        directories.remove(dir.path)
        dir.observer.close()
    }

    @Synchronized
    override fun close() {
        closed = true
        directories.values.toList().forEach(::stop)
        trees.clear()
    }
}
