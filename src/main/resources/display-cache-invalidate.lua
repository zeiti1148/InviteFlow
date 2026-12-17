-- Cancel the load as well as the data so a pre-commit read cannot refill after this deletion.
return redis.call('DEL', KEYS[1], KEYS[2])
