local key = KEYS[1]
local operation = ARGV[1]
local mode = redis.call('HGET', key, 'mode')

if operation == 'init' then
    if mode or redis.call('EXISTS', key) ~= 0 then return 'exists' end
    redis.call('HSET', key, 'mode', 'open', 'epoch', ARGV[2])
    return 'ok'
end
if not mode then return 'missing' end

local epoch = redis.call('HGET', key, 'epoch')
local requested = redis.call('HGET', key, 'migration_requested')
local lock = redis.call('HGET', key, 'migration_lock')
local revision = redis.call('HGET', key, 'migration_revision')
local external = redis.call('HGET', key, 'migration_external')
local migration = requested or lock or revision or external

local function digest(value)
    return value and #value == 64 and string.match(value, '^[0-9a-f]+$')
end

local function migration_sealed()
    return mode == 'sealed' and requested == epoch and lock == epoch and revision
        and digest(external) and redis.call('HEXISTS', key, 'sealed_at') == 1
        and redis.call('PTTL', key) == -1
end

if operation == 'pause' or operation == 'pause-source-migration' then
    local source = operation == 'pause-source-migration'
    if mode == 'open' then
        if migration then return 'migration-locked' end
        if source and redis.call('PTTL', key) ~= -1 then return 'volatile' end
        redis.call('HSET', key, 'mode', 'closed', 'epoch', ARGV[2])
        if source then
            redis.call('HSET', key, 'migration_requested', ARGV[2], 'migration_revision', '0')
        end
        return ARGV[2]
    end
    if source then
        if requested ~= epoch or not revision then return 'wrong-mode' end
    elseif migration then
        return 'migration-locked'
    end
    return epoch
end

if operation == 'require-source-migration' or operation == 'resume-source-migration' then
    if not epoch or epoch ~= ARGV[2] then return 'wrong-epoch' end
    if not migration_sealed() then return 'migration-not-sealed' end
    if operation == 'require-source-migration' then return 'ok' end
    if (ARGV[3] ~= 'reconciled' and ARGV[3] ~= 'restored') or not digest(ARGV[4]) then
        return 'evidence-required'
    end
    -- 清除锁与开放写入只允许在同一 Redis 操作中发生。
    redis.call('HSET', key, 'mode', 'open')
    redis.call('HDEL', key, 'sealed_at', 'migration_requested', 'migration_revision', 'migration_lock', 'migration_external')
    return 'ok'
end

if operation == 'seal' or operation == 'seal-source-migration' or operation == 'resume'
        or operation == 'abort' or operation == 'resolve' then
    if not epoch or epoch ~= ARGV[2] then return 'wrong-epoch' end
    if operation == 'resume' or operation == 'abort' then
        if lock or external or (operation == 'resume' and migration) then return 'migration-locked' end
        local required = operation == 'resume' and 'sealed' or 'closed'
        if mode ~= required then return 'wrong-mode' end
        redis.call('HSET', key, 'mode', 'open')
        redis.call('HDEL', key, 'sealed_at', 'migration_requested', 'migration_revision')
        return 'ok'
    end
    if operation == 'seal' and migration then return 'migration-locked' end
    if operation == 'seal-source-migration' then
        if requested ~= epoch or not revision then return 'wrong-mode' end
        if migration_sealed() then
            if external ~= ARGV[4] then return 'evidence-mismatch' end
            return redis.call('HGET', key, 'sealed_at')
        end
        if lock or external or redis.call('PTTL', key) ~= -1 then return 'migration-not-sealable' end
        if not digest(ARGV[4]) then return 'evidence-required' end
    end
    if operation == 'seal' and mode == 'sealed' then
        return redis.call('HGET', key, 'sealed_at')
    end
    if mode ~= 'closed' then return 'wrong-mode' end
    if operation == 'resolve' then
        local field = ARGV[3] or ''
        if not string.match(field, '^active:.+') and not string.match(field, '^failed:.+') then
            return 'unknown-ticket'
        end
        if redis.call('HDEL', key, field) == 0 then return 'unknown-ticket' end
        return 'ok'
    end
    if operation == 'seal-source-migration' then
        -- 避免 PostgreSQL 检查期间有恢复票据完整进出 Redis，导致使用过时的排空结果。
        if redis.call('HLEN', key) ~= 4 or revision ~= ARGV[3] then return 'busy' end
    elseif redis.call('HLEN', key) ~= 2 then
        return 'busy'
    end
    local now = redis.call('TIME')
    local sealed_at = string.format('%s.%06d', now[1], tonumber(now[2]))
    if operation == 'seal-source-migration' then
        redis.call('HSET', key, 'mode', 'sealed', 'sealed_at', sealed_at,
            'migration_lock', epoch, 'migration_external', ARGV[4])
    else
        redis.call('HSET', key, 'mode', 'sealed', 'sealed_at', sealed_at)
    end
    return sealed_at
end

local ticket = 'active:' .. ARGV[2]
if operation == 'begin' or operation == 'child' or operation == 'recover' or operation == 'recover-closed' then
    if lock or external then return 'closed' end
    if operation == 'begin' and mode ~= 'open' then return 'closed' end
    if operation == 'recover-closed' and (mode ~= 'closed' or migration) then return 'closed' end
    if mode ~= 'open' and mode ~= 'closed' then return 'closed' end
    if operation == 'child' and redis.call('HEXISTS', key, 'active:' .. ARGV[4]) == 0 then
        return 'no-parent'
    end
    if redis.call('HEXISTS', key, 'failed:' .. ARGV[2]) ~= 0 then return 'duplicate' end
    local now = redis.call('TIME')
    if redis.call('HSETNX', key, ticket, now[1] .. ' ' .. ARGV[3]) == 0 then return 'duplicate' end
    if revision then redis.call('HINCRBY', key, 'migration_revision', 1) end
    return 'ok'
end

if operation == 'complete' or operation == 'fail' then
    local active = redis.call('HGET', key, ticket)
    if not active then return 'unknown-ticket' end
    if operation == 'fail' then
        redis.call('HSET', key, 'failed:' .. ARGV[2], active .. ' ' .. ARGV[3])
    end
    redis.call('HDEL', key, ticket)
    return 'ok'
end

return 'unknown-operation'
