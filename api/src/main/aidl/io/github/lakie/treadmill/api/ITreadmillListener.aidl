package io.github.lakie.treadmill.api;

import io.github.lakie.treadmill.api.TreadmillState;

/** Підписка на стан доріжки (до 10 разів на секунду). oneway: сервіс не чекає клієнта. */
oneway interface ITreadmillListener {
    void onState(in TreadmillState state);
}
