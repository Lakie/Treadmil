package io.github.lakie.treadmill.app.console

import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.library.PlanRef
import io.github.lakie.treadmill.console.library.SpeedRef
import io.github.lakie.treadmill.console.library.Workout

/** Вибрана, але ще не запущена програма (`ConsoleRuntime.programChoice`). Лише опис — нічого не шле. */
sealed class ProgramChoice {
    abstract val title: String

    /** Вбудована програма з фіксованими швидкостями. */
    data class Classic(val program: Program) : ProgramChoice() {
        override val title: String get() = program.name
    }

    /** Тренування бібліотеки: швидкості — особисті, підтверджуються перед стартом. */
    data class Library(val workout: Workout, val choice: SpeedRef?, val plan: PlanRef?) : ProgramChoice() {
        override val title: String get() = workout.nameUk
    }
}
