1 Million Clients total
Average: 30% client base with 1-5 transactions per day
Peak: client usage 10-20 transactions per client (pay day)


Phase 1.
Lets build a monolith modularised solution one service that will serve aggregation api traffic and be a worker that 
consumes transaction events for persistence to the database.

Why this approach? We are not happy with the worker and the API having to share the same database managing data access 
object between the two may become a pain an option is to have the worker to transformation and send create/update 
requests to the api but we will address this later.


Future things to address:
1. Consider keeping cache of customer last seen unprocessed transaction id/date that we invalidate once transaction is 
processed, this will allow us to let the client know if their data is outdated and by how many days.
2. How do we handle duplicates? consider exact vs duplicate id with different monetary entries. How do we tie this in with recon?
3. How do we handle correction?
4. File processing, we will start off by reading a whole file in one short to simplify things, but we need to think about
the file size and how we ensure we can read in parts. e.g. if csv we probably need to have a file size limit and think 
of batch of files for one upload some file name pattern that helps identify a batch. parquet would be ideal as we can 
store a lot of data in one file and we can still query the file in parts. Favour is for parquet to save on storage cost 
but will have to consider read speeds, parquet read speed advantage is usually due to not having to read all columns, 
might be more expensive than CSV with requiring a full row of data. Still storage saving might be worth it?
5. Transaction Figerprint may lead to issues when we extend the transaction schema, fingerprints may have mismatches or misleading matches.