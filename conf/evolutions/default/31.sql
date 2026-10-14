# --- !Ups

-- createExperiment used to add the user's default language twice (once in newExperiment and
-- again in createExperiment) and experiments_languages had no key to stop it. Remove the
-- duplicate rows, keeping the first of each pair, then enforce uniqueness going forward.
delete from experiments_languages
where exists (
  select 1 from experiments_languages d
  where d.experiments_id = experiments_languages.experiments_id
    and d.languages_id = experiments_languages.languages_id
    and d._ROWID_ < experiments_languages._ROWID_
);

alter table experiments_languages add constraint uq_experiments_languages unique (experiments_id, languages_id);

# --- !Downs

alter table experiments_languages drop constraint if exists uq_experiments_languages;
