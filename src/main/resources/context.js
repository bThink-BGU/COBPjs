/* global ctx_proxy */ // <-- Turn off warnings

/**
 * Calls the JS function that is the effect of an event.
 * @param {string} eventName
 * @param db database access of the running effect
 * @param {BEvent} event
 */
let __cobp_effect__

/** The context: an SQL database that b-threads read and effects change. */
const ctx = (function () {
    const effectFunctions = Object.create(null)

    function isString(value) {
        return typeof value === 'string' || value instanceof String
    }

    function string(call, value) {
        if (!isString(value)) {
            throw new Error(call + ': the first argument must be a string, not ' + value)
        }
        return String(value)
    }

    function params(call, value) {
        if (value === undefined || value === null) {
            return null
        }
        if (typeof value !== 'object') {
            throw new Error(call + ': the parameters must be an object, not ' + value)
        }
        return value
    }

    __cobp_effect__ = function (eventName, db, event) {
        effectFunctions[eventName]({
            query: function (sql, p) {
                return db.query(string('db.query', sql), params('db.query', p))
            },
            exec: function (sql, p) {
                return db.exec(string('db.exec', sql), params('db.exec', p))
            }
        }, event)
    }

    return Object.freeze({
        /** Defines tables and views: CREATE and ALTER statements. */
        schema: function (sql) {
            ctx_proxy.schema(string('ctx.schema', sql))
        },
        /** Inserts the initial rows of a table, given as column-to-value objects. */
        populate: function (table, rows) {
            const name = string('ctx.populate', table)
            if (!Array.isArray(rows)) {
                throw new Error('ctx.populate: the rows must be an array')
            }
            ctx_proxy.populate(name, rows)
        },
        /** Changes the initial data. */
        exec: function (sql, p) {
            ctx_proxy.exec(string('ctx.exec', sql), params('ctx.exec', p))
        },
        /** Defines a named query. */
        query: function (name, sql) {
            if (arguments.length > 2) {
                throw new Error('ctx.query: there is no key option anymore. The identity of a query\'s results is'
                    + ' the primary keys of its source tables, which it must select')
            }
            const queryName = string('ctx.query', name)
            if (!isString(sql)) {
                throw new Error('ctx.query: the query must be an SQL string')
            }
            ctx_proxy.defineQuery(queryName, String(sql))
        },
        /** Defines what selecting an event does to the context: SQL, or a function (db, event). */
        effect: function (eventName, sqlOrFunction) {
            const name = string('ctx.effect', eventName)
            if (isString(sqlOrFunction)) {
                ctx_proxy.defineEffect(name, String(sqlOrFunction))
            } else if (typeof sqlOrFunction === 'function') {
                ctx_proxy.defineEffect(name, null)
                effectFunctions[name] = sqlOrFunction
            } else {
                throw new Error('ctx.effect: the effect of ' + name + ' must be an SQL string or a function')
            }
        },
        /** The rows of a defined query, or of a read statement. */
        runQuery: function (nameOrSql, p) {
            return ctx_proxy.runQuery(string('ctx.runQuery', nameOrSql), params('ctx.runQuery', p))
        }
    })
})()

const db = Object.freeze({
    query: function () {
        throw new Error('db is available only inside an effect function')
    },
    exec: function () {
        throw new Error('db is available only inside an effect function')
    }
})