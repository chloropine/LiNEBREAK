package cc.linebreak.feature.system

/**
 * `SceneWindow` lives in `:core` ([cc.linebreak.core.scene.SceneWindowClient]) so the in-app browser
 * (`:feature:media`) can open links from its window; this name keeps the system and session call
 * sites unchanged.
 */
typealias SceneWindowClient = cc.linebreak.core.scene.SceneWindowClient
