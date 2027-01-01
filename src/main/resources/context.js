/* global ctx_proxy */ // <-- Turn off warnings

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

    /**
     * Makes a definition call, which must be made at the top level; body gets how to reject its arguments. The
     * call fails the start however it fails, also while reading an argument.
     */
    function definition(call, body) {
        ctx_proxy.checkDefining(call)
        let done = false
        try {
            body(function (message) {
                ctx_proxy.failDefinition(call, call + ': ' + message)
            })
            done = true
        } finally {
            if (!done) {
                ctx_proxy.definitionThrew(call)
            }
        }
    }

    /** An argument as text for an error message. It must not throw, or the error would be another one. */
    function describe(value) {
        try {
            return String(value)
        } catch (e) {
            return 'a value of type ' + typeof value
        }
    }

    /** The message of a thrown value, if it can be had without running code of the program; else null. */
    function messageOf(thrown) {
        if (typeof thrown === 'string') {
            return thrown
        }
        try {
            const message = Object.getOwnPropertyDescriptor(thrown, 'message')
            return message && typeof message.value === 'string' ? message.value : null
        } catch (e) {
            return null // not an object
        }
    }

    /** Reads an argument of a definition, which can run code of the program; reject gets what that threw. */
    function reading(reject, read) {
        try {
            return read()
        } catch (e) {
            const message = messageOf(e)
            reject('the call threw an error' + (message ? ': ' + message : ''))
        }
    }

    /**
     * Makes a call of db or a read of ctx. Inside a function effect, one that throws fails the effect, whatever
     * it threw and whether or not the function catches it.
     */
    function effectCall(name, body) {
        let done = false
        try {
            const result = body()
            done = true
            return result
        } finally {
            if (!done) {
                ctx_proxy.effectCallThrew(name)
            }
        }
    }

    /** reject gets the message without the call's name; without it, the failure is only raised. */
    function string(call, value, reject) {
        if (!isString(value)) {
            const message = 'the first argument must be a string, not ' + describe(value)
            reject ? reject(message) : fail(call + ': ' + message)
        }
        return reject ? reading(reject, function () {
            return String(value)
        }) : String(value)
    }

    function params(call, value, reject) {
        if (value === undefined || value === null) {
            return null
        }
        if (typeof value !== 'object') {
            const message = 'the parameters must be an object, not ' + describe(value)
            reject ? reject(message) : fail(call + ': ' + message)
        }
        return value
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
            query: function (sql, p) {
                return effectCall('db.query', function () {
                    return db.query(string('db.query', sql), params('db.query', p))
                })
            },
            exec: function (sql, p) {
                return effectCall('db.exec', function () {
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
    const noDb = function (name) {
        return function () {
            effectCall(name, function () {
                fail('db is available only inside an effect function')
            })
        }
    }
    __cobp_no_db__ = Object.freeze({query: noDb('db.query'), exec: noDb('db.exec')})

    return Object.freeze({
        /** Defines tables and views: CREATE and ALTER statements. */
        schema: function (sql) {
            definition('ctx.schema', function (reject) {
                ctx_proxy.schema(string('ctx.schema', sql, reject))
            })
        },
        /** Inserts the initial rows of a table, given as column-to-value objects. */
        populate: function (table, rows) {
            definition('ctx.populate', function (reject) {
                const name = string('ctx.populate', table, reject)
                if (!Array.isArray(rows)) {
                    reject('the rows must be an array')
                }
                ctx_proxy.populate(name, rows)
            })
        },
        /** Changes the initial data. */
        exec: function (sql, p) {
            definition('ctx.exec', function (reject) {
                ctx_proxy.exec(string('ctx.exec', sql, reject), params('ctx.exec', p, reject))
            })
        },
        /** Defines a named query. */
        query: function (name, sql) {
            const count = arguments.length
            definition('ctx.query', function (reject) {
                if (count > 2) {
                    reject('there is no key option anymore. The identity of a query\'s results is the primary keys'
                        + ' of its source tables, which it must select')
                }
                const queryName = string('ctx.query', name, reject)
                if (!isString(sql)) {
                    reject('the query must be an SQL string')
                }
                ctx_proxy.defineQuery(queryName, string('ctx.query', sql, reject))
            })
        },
        /** Defines what selecting an event does to the context: SQL, or a function (db, event). */
        effect: function (eventName, sqlOrFunction) {
            definition('ctx.effect', function (reject) {
                const name = string('ctx.effect', eventName, reject)
                if (isString(sqlOrFunction)) {
                    ctx_proxy.defineEffect(name, string('ctx.effect', sqlOrFunction, reject))
                } else if (typeof sqlOrFunction === 'function') {
                    ctx_proxy.defineEffect(name, null)
                    effectFunctions[name] = sqlOrFunction
                } else {
                    reject('the effect of ' + name + ' must be an SQL string or a function')
                }
            })
        },
        /** The rows of a defined query, or of a read statement. */
        runQuery: function (nameOrSql, p) {
            return effectCall('ctx.runQuery', function () {
                return ctx_proxy.runQuery(string('ctx.runQuery', nameOrSql), params('ctx.runQuery', p))
            })
        },
        /**
         * Defines a contextual b-thread: fn(seed) runs as a live copy for every result of the query. The copy
         * is removed when its result leaves the context, unless options.endWithContext is false.
         */
        bthread: function (name, queryName, fn, options) {
            definition('ctx.bthread', function (reject) {
                const cbtName = string('ctx.bthread', name, reject)
                if (!isString(queryName)) {
                    reject('the query of ' + cbtName + ' must be a string')
                }
                if (typeof fn !== 'function') {
                    reject('the body of ' + cbtName + ' must be a function')
                }
                const query = string('ctx.bthread', queryName, reject)
                const endWithContext = reading(reject, function () {
                    return !(options && options.endWithContext === false)
                })
                ctx_proxy.defineCbt(cbtName, query, endWithContext)
                cbtFunctions[cbtName] = fn
            })
        },
        /** Whether the result a seed stands for is in the context. */
        isActive: function (seed) {
            return effectCall('ctx.isActive', function () {
                return ctx_proxy.isActive(seed)
            })
        },
        /** A row that keeps the current values of a seed. */
        freeze: function (seedOrRow) {
            return effectCall('ctx.freeze', function () {
                return ctx_proxy.freeze(seedOrRow)
            })
        }
    })
})()

const db = __cobp_no_db__
