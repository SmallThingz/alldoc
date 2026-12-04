"""One strict current-cohort source profile; no import-time I/O or numeric cohort defaults."""
import json
from collections import Counter

PROFILE_KEYS = {'schemaVersion','kind','sourceBasis','sourcePins','selectors','sourceDeclarations','appSourceOverlay','sourceAdoptions','classData','appOriginMode','uiAuthority','metadataSchema','caseProfiles'}
MODES = {'CURRENT_CLOSED_MATCHING_COMMAND','REUSED_PRIOR_FAILED_COMMAND'}
STATUS = 'PASS_UNSIGNED_CURRENT_COHORT_METADATA'
SCOPE = 'CURRENT_COHORT_SDK_METADATA'
CASE_ROUTES = {'plain_singleton','publication_cooperative','worksheet_landscape','both_strips','external_unqualified','pdf_rtl_diagnostic','mounted_retry','native_gutter'}


def source_view(profile_pin, read, require, need_compile=False, need_cases=False):
    def document(row):
        require(isinstance(row,dict) and set(row)=={'path','bytes','sha256'}, 'UNBOUND exact cohort input pin')
        return json.loads(read(row))
    p = document(profile_pin)
    require(set(p)==PROFILE_KEYS and p['schemaVersion']==1 and p['kind']=='CURRENT_COHORT_PROFILE'
            and p['sourceBasis']=='MIXED_PINNED_SOURCE_CLOSURE_NOT_SINGLE_GIT_SNAPSHOT', 'Current cohort profile shape differs')
    require(p['appOriginMode'] in MODES, 'UNBOUND explicit APP origin mode')
    source, manifest, declarations = (document(p[key]) for key in ('sourcePins','selectors','sourceDeclarations'))
    overlay = document(p['appSourceOverlay'])
    document(p['metadataSchema']); document(p['uiAuthority'])
    selectors = source['selectors']
    require(isinstance(selectors,list) and selectors and len(selectors)==len(set(selectors))
            and all(isinstance(v,str) and v.count('#')==1 for v in selectors), 'Unique ordered current selectors required')
    owners = dict(Counter(s.split('#',1)[0] for s in selectors))
    app = [s for s in selectors if s.startswith('app.smallthingz.alldoc.')]
    ui = [s for s in selectors if s.startswith('smallthingz.')]
    require(len(app)+len(ui)==len(selectors) and all(owners[o]==len(source['selectedOwnerMethods'][o]) for o in owners)
            and set(owners)==set(source['selectedOwnerMethods'])
            and {o+'#'+m for o,methods in source['selectedOwnerMethods'].items() for m in methods}==set(selectors),
            'Exact namespace/owner/method selection differs')
    rows = source['kotlinSources']+source['javaSources']
    require(rows and len({row['path'] for row in rows})==len(rows)
            and source['sourceFileCount']==len(rows) and source['sourceBytes']==sum(row['bytes'] for row in rows)
            and source['selectedCount']==len(selectors) and source['selectedAppCount']==len(app)
            and source['selectedUiCount']==len(ui) and source['selectedOwnerCount']==len(owners), 'Source-derived cohort metrics differ')
    counts = source['expectedOwnedTestAnnotationsByClass']
    require(declarations['sourcePins']==manifest['sourcePins']==p['sourcePins']
            and declarations['selected']==manifest['selectors']==selectors and manifest['ownerCounts']==owners
            and {owner:len(methods) for owner,methods in declarations['byOwner'].items()}==counts
            and all(len(methods)==len(set(methods)) for methods in declarations['byOwner'].values())
            and declarations['sourceDeclarations']==source['expectedOwnedTestAnnotations']==sum(counts.values())
            and set(selectors)<={owner+'#'+m for owner,methods in declarations['byOwner'].items() for m in methods},
            'Full source annotation inventory versus selected subset differs')
    for row in rows+[source['manifest'],source['serviceRegistration']]:
        read(row)
    require(overlay['kotlinSourceCount']==len(overlay['selectedSources']) and overlay['selectedSources'], 'Exact APP source overlay count differs')
    for row in overlay['selectedSources']:
        read(row)
    require(p['sourceAdoptions'], 'Known source adoption required')
    adoptions = [document(row) for row in p['sourceAdoptions']]
    if need_compile:
        require(isinstance(p['classData'],dict), 'UNBOUND actual closed current class authority')
    cases = document(p['caseProfiles']) if need_cases else None
    if need_cases:
        require(cases['sourcePins']==p['sourcePins'] and cases['selectors']==selectors
                and set(cases['profiles'])==set(selectors)
                and all(row.get('route') in CASE_ROUTES for row in cases['profiles'].values()), 'Explicit per-case profile for every current selector required')
    return dict(profile=p,profilePin=profile_pin,source=source,selectors=selectors,owners=owners,
        declarations=declarations,overlay=overlay,adoptions=adoptions,cases=cases,
        counts=dict(selectedTotal=len(selectors),appNamespace=len(app),uiComponent=len(ui),ownerCount=len(owners),
                    sourceFileCount=len(rows),kotlinSourceCount=len(source['kotlinSources']),javaSourceCount=len(source['javaSources']),
                    sourceBytes=sum(row['bytes'] for row in rows),sourceTestDeclarations=sum(counts.values())))


def metadata_view(metadata, cohort, require):
    """Join a measured SDK report to this source profile; no artifact/sign/install credit."""
    p,c=cohort['profile'],cohort['counts']
    require(metadata['schemaVersion']==1 and metadata['status']==STATUS and metadata['scope']==SCOPE and metadata['errors']==[],
            'Current-cohort SDK report did not qualify')
    require(metadata['inputs'].get(cohort['profilePin']['path'])==cohort['profilePin']
            and metadata['source']['sourcePins']==p['sourcePins'] and metadata['source']['selectorManifest']==p['selectors']
            and metadata['source']['supportProjections']==p['sourcePins'] and metadata['source']['appSourceOverlay']==p['appSourceOverlay'],
            'SDK measured source/profile identity differs')
    selection=metadata['selection']
    require(all(selection[key]==c[key] for key in ('selectedTotal','appNamespace','uiComponent'))
            and selection['ownerCounts']==cohort['owners'] and selection['selectors']==cohort['selectors']
            and set(selection['ownerDefinitions'])==set(cohort['owners']), 'Measured SDK selection/namespace/owners differ')
    require(all(metadata['closure'][key]==c[key] for key in ('sourceFileCount','kotlinSourceCount','javaSourceCount','sourceBytes','sourceTestDeclarations')),
            'Measured SDK full source declaration/closure counts differ')
    require(metadata['compiler']['originAppProducerWholeCommandPassed'] is (p['appOriginMode']=='CURRENT_CLOSED_MATCHING_COMMAND')
            and metadata['compiler']['matchingClassCommandPassed'] is True, 'SDK APP-origin mode differs')
    return metadata
