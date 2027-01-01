/* global bp */ // <-- Turn off warnings

/** Short forms of the bp calls, and b-threads whose sync adds a per-b-thread stack of statement parts. */

/**
 * Tests if `o` is a javascript Set
 * @param o
 * @returns true iff `o` is a Set
 */
function isJSSet(o) {
    try {
        Set.prototype.has.call(o) // throws if o is not an object or has no [[SetData]]
        return true
    } catch (e) {
        return false
    }
}

/**
 * Registers a b-thread whose bp.thread.data has request, waitFor, block and interrupt arrays, which sync adds
 * to its statements.
 * @param {string} name of new b-thread
 * @param {object} data the initial data for the b-thread. Optional.
 * @param {function} fn entry point of new b-thread
 */
function bthread(name, data, fn) {
    if (!fn) {
        // data is missing, we were invoked with 2 args
        fn = data;
        data = {};

    }
    if (!data.request) {
        data.request = [];
    }
    if (!data.waitFor) {
        data.waitFor = [];
    }
    if (!data.block) {
        data.block = [];
    }
    if (!data.interrupt) {
        data.interrupt = [];
    }
    // The data is set by the b-thread itself: BPjs gives a b-thread that is registered with data no store proxy
    // until its first sync, and bp.fork() before that sync throws.
    bp.registerBThread(name, function () {
        bp.thread.data = data;
        if (!data.syncDecorator) {
            data.syncDecorator = __sync__;
        }
        fn();
    });
}

/**
 * Appends the b-thread's event sets of one field to a sync statement.
 * @param {SyncStatement} stmt the statement to add to
 * @param {string} field the field: waitFor, block or interrupt
 * @param value not used; the event sets are read from bp.thread.data[field]
 * @private
 */
function __appendToStmtPart__(stmt, field, value) {
    if (bp.thread.data[field].length === 0) {
        return;
    }
    if (Array.isArray(stmt[field])) {
        stmt[field] = stmt[field].concat(bp.thread.data[field]);
    } else {
        if (stmt[field]) {
            stmt[field] = [stmt[field]].concat(bp.thread.data[field]);
        } else {
            stmt[field] = bp.thread.data[field];
        }
    }
}

/**
 * The default bp.thread.data.syncDecorator: a BPjs sync with the b-thread's stack added. It takes the arguments
 * of sync and returns the selected event.
 */
let __sync__ = function (stmt, syncData, isHot) {
    isHot = isHot || false;
    stmt = __prepareStatement__(stmt);
    return syncData ? bp.hot(isHot).sync(stmt, syncData) : bp.hot(isHot).sync(stmt);
};

/** A copy of the statement, which may be missing, with the b-thread's stack added. */
const __prepareStatement__ = function(statement) {
    let stmt = {};
    if (typeof statement !== 'undefined' && statement !== null) {
        Object.assign(stmt,statement);
    }

    __appendToStmtPart__(stmt, 'waitFor', bp.thread.data.waitFor);
    __appendToStmtPart__(stmt, 'block', bp.thread.data.block);
    __appendToStmtPart__(stmt, 'interrupt', bp.thread.data.interrupt);

    // Implementation note: we use [].concat.apply(...) to flatten arrays that
    // may have been passed to `request`. This is not needed in waitFor etc.,
    // because these arguments accept event sets, while `request` needs explicit events

    if (bp.thread.data.request.length > 0) {
        if (stmt.request) {
            if (!Array.isArray(stmt.request)) {
                stmt.request = [stmt.request];
            }
            stmt.request = stmt.request.concat([].concat.apply([], bp.thread.data.request));
        } else {
            stmt.request = [].concat.apply([], bp.thread.data.request);
        }
    }
    return stmt;
};

/**
 * Enters a synchronization point. Honors the RWBI stack.
 *
 * Can also be used as `sync()`. This causes the b-thread to sync using only
 * its RWBI stack. It fails in a b-thread registered with bp.registerBThread,
 * which has no syncDecorator.
 *
 * @param {SyncStatement} [stmt] what this sync requests, waits for, blocks and is interrupted by, besides the stack
 * @param {Object} [syncData] passed to bp.sync unless falsy
 * @param {Boolean} [isHot=false] a hot sync is one that liveness verification requires the b-thread to leave
 * @returns {BEvent} The selected event
 */
const sync = function (stmt, syncData, isHot) {
    return bp.thread.data.syncDecorator(stmt, syncData, isHot);
};

/**
 * Whether the caller runs in a b-thread: reading bp.thread.name throws elsewhere.
 * @returns {boolean}
 */
function isInBThread() {
    try {
        let a = bp.thread.name
        return true
    } catch (ex) {
        return false
    }
}

/**
 * Throws an Error that names the caller if it was not called from where it is expected to be.
 * @param caller The caller function name
 * @param expectInBThread true for a b-thread, false for the global scope
 */
function testInBThread(caller, expectInBThread) {
    if (expectInBThread && !isInBThread())
        throw new Error(String('The function ' + caller + ' must be called by a b-thread'))
    if (!expectInBThread && isInBThread())
        throw new Error(String('The function ' + caller + ' must be called from the global scope'))
}

/** Short for bp.EventSet: the events for which callback returns true. */
function EventSet(name, callback) {
    return bp.EventSet(name, callback)
}

/** Short for bp.Event(name) and, if a second argument is given, bp.Event(name, data). */
function Event(name, data) {
    return (arguments.length === 2) ? bp.Event(name, data) : bp.Event(name)
}
