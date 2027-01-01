/* global ctx_proxy */ // <-- Turn off warnings

/**
 * The ctx API of a contextual b-program, and the functions through which the Java side runs function effects and
 * live copies.
 */

/**
 * Calls the JS function that is the effect of an event.
 * @param {string} eventName
 * @param db database access of the running effect
 * @param {BEvent} event
 */
let __cobp_effect__

/**
 * Copies the plain objects and arrays of event data; every other value is kept.
 * @param data
 */
let __cobp_copy__

/** What db is outside function effects. */
let __cobp_no_db__

/**
 * Starts a live copy of a contextual b-thread.
 * @param {string} liveCopyName
 * @param {string} cbtName
 * @param seed the result the live copy is for
 */
let __cobp_spawn__

/** The context: an SQL database that b-threads read and effects change. */
const ctx = (function () {
    const effectFunctions = Object.create(null)
    const cbtFunctions = Object.create(null)

    function isString(value) {
        return typeof value === 'string' || value instanceof String
    }

    // Errors are raised in Java: one that JS throws in a b-thread would not be reported as a violation.
    function fail(message) {
        ctx_proxy.fail(message)
    }

    /** An argument as text for an error message. It must not throw, or the error would be another one. */
    function describe(value) {
        try {
            return String(value)
        } catch (e) {
            return 'a value of type ' + typeof value
        }
    }

    function string(call, value) {
        // an object that only has String's prototype passes isString, but cannot be turned into a string
        if (!isString(value) || typeof value !== 'string' && Object.prototype.toString.call(value) !== '[object String]') {
            fail(call + ': the first argument must be a string, not ' + describe(value))
        }
        return String(value)
    }

    function params(call, value) {
        if (value === undefined || value === null) {
            return null
        }
        if (typeof value !== 'object') {
            fail(call + ': the parameters must be an object, not ' + describe(value))
        }
        return value
    }

    /**
     * Makes a call of db or a read of ctx. In a function effect, one that throws leaves the context as it was,
     * undoing also what program code changed while the arguments were read.
     */
    function atomically(call) {
        if (!ctx_proxy.isInFunctionEffect()) {
            return call()
        }
        let result
        ctx_proxy.atomically(function () {
            result = call()
        })
        return result
    }

    function copy(value, copies) {
        if (!ctx_proxy.isPlain(value)) {
            return value
        }
        if (copies.has(value)) {
            return copies.get(value)
        }
        const array = Array.isArray(value)
        const result = array ? new Array(value.length) : Object.create(Object.getPrototypeOf(value))
        copies.set(value, result)
        Object.getOwnPropertyNames(value).forEach(function (name) {
            if (array && name === 'length') {
                return
            }
            const property = Object.getOwnPropertyDescriptor(value, name)
            if ('value' in property) {
                property.value = copy(property.value, copies)
            }
            Object.defineProperty(result, name, property)
        })
        return result
    }

    __cobp_copy__ = function (data) {
        return copy(data, new Map())
    }

    __cobp_effect__ = function (eventName, db, event) {
        effectFunctions[eventName]({
            /**
             * The rows of one read statement, with the effect's changes so far; p holds its parameters. Like exec,
             * it works only while the effect runs, and a call that throws leaves the context unchanged.
             */
            query: function (sql, p) {
                return atomically(function () {
                    return db.query(string('db.query', sql), params('db.query', p))
                })
            },
            /**
             * Runs INSERT, UPDATE, DELETE and MERGE statements with the parameters p, all of them or none.
             * Returns the number of rows changed.
             */
            exec: function (sql, p) {
                return atomically(function () {
                    return db.exec(string('db.exec', sql), params('db.exec', p))
                })
            }
        }, event)
    }

    __cobp_spawn__ = function (liveCopyName, cbtName, seed) {
        const fn = cbtFunctions[cbtName]
        // here bthread is the global function, not ctx.bthread
        bthread(liveCopyName, function () {
            fn(seed)
        })
    }

    // db outside the function effects that get their own: every call of it fails
    const noDb = function () {
        fail('db is available only inside an effect function')
    }
    __cobp_no_db__ = Object.freeze({query: noDb, exec: noDb})

    return Object.freeze({
        /** Defines tables and views: CREATE and ALTER statements. */
        schema: function (sql) {
            ctx_proxy.checkDefining('ctx.schema')
            ctx_proxy.schema(string('ctx.schema', sql))
        },
        /** Inserts the initial rows of a table, given as column-to-value objects. */
        populate: function (table, rows) {
            ctx_proxy.checkDefining('ctx.populate')
            const name = string('ctx.populate', table)
            if (!Array.isArray(rows)) {
                fail('ctx.populate: the rows must be an array')
            }
            ctx_proxy.populate(name, rows)
        },
        /** Changes the initial data. */
        exec: function (sql, p) {
            ctx_proxy.checkDefining('ctx.exec')
            ctx_proxy.exec(string('ctx.exec', sql), params('ctx.exec', p))
        },
        /** Defines a named query. */
        query: function (name, sql) {
            ctx_proxy.checkDefining('ctx.query')
            if (arguments.length > 2) {
                fail('ctx.query: there is no key option anymore. The identity of a query\'s results is the primary'
                    + ' keys of its source tables, which it must select')
            }
            const queryName = string('ctx.query', name)
            if (!isString(sql)) {
                fail('ctx.query: the query must be an SQL string')
            }
            ctx_proxy.defineQuery(queryName, string('ctx.query', sql))
        },
        /** Defines what selecting an event does to the context: SQL, or a function (db, event). */
        effect: function (eventName, sqlOrFunction) {
            ctx_proxy.checkDefining('ctx.effect')
            const name = string('ctx.effect', eventName)
            if (isString(sqlOrFunction)) {
                ctx_proxy.defineEffect(name, string('ctx.effect', sqlOrFunction))
            } else if (typeof sqlOrFunction === 'function') {
                ctx_proxy.defineEffect(name, null)
                effectFunctions[name] = sqlOrFunction
            } else {
                fail('ctx.effect: the effect of ' + name + ' must be an SQL string or a function')
            }
        },
        /** The rows of a defined query, or of a read statement. */
        runQuery: function (nameOrSql, p) {
            return atomically(function () {
                return ctx_proxy.runQuery(string('ctx.runQuery', nameOrSql), params('ctx.runQuery', p))
            })
        },
        /**
         * Defines a contextual b-thread: fn(seed) runs as a live copy for every result of the query. The copy
         * is removed when its result leaves the context, unless options.endWithContext is false.
         */
        bthread: function (name, queryName, fn, options) {
            ctx_proxy.checkDefining('ctx.bthread')
            const cbtName = string('ctx.bthread', name)
            if (!isString(queryName)) {
                fail('ctx.bthread: the query of ' + cbtName + ' must be a string')
            }
            if (typeof fn !== 'function') {
                fail('ctx.bthread: the body of ' + cbtName + ' must be a function')
            }
            const query = string('ctx.bthread', queryName)
            const endWithContext = !(options && options.endWithContext === false)
            ctx_proxy.defineCbt(cbtName, query, endWithContext)
            cbtFunctions[cbtName] = fn
        },
        /** Whether the result a seed stands for is in the context. */
        isActive: function (seed) {
            return ctx_proxy.isActive(seed)
        },
        /** A row that keeps the current values of a seed. */
        freeze: function (seedOrRow) {
            return ctx_proxy.freeze(seedOrRow)
        }
    })
})()

const db = __cobp_no_db__
