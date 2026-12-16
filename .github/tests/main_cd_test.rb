require 'minitest/autorun'
require 'yaml'
require 'tmpdir'
require 'open3'
require 'json'

class MainCdTest < Minitest::Test
  def workflow(path)
    YAML.load_file(File.join('.github/workflows', path))
  end

  def test_main_push_runs_ci
    assert_includes workflow('ci.yml')[true]['push']['branches'], 'main'
  end

  def test_gradle_configuration_cache_is_enabled_with_setup_gradle_cache
    ci = workflow('ci.yml')
    steps = ci.fetch('jobs').fetch('build').fetch('steps')
    setup_gradle = steps.find { |step| step['uses'].to_s.start_with?('gradle/actions/setup-gradle@') }
    refute_nil setup_gradle
    assert_match(%r{\Agradle/actions/setup-gradle@[0-9a-f]{40}\z}, setup_gradle.fetch('uses'))
    assert_equal "${{ (github.event_name == 'pull_request' && github.event.pull_request.head.repo.full_name != github.repository) || (github.event_name != 'pull_request' && github.ref != 'refs/heads/develop' && github.ref != 'refs/heads/main') }}",
                 setup_gradle.fetch('with').fetch('cache-read-only')
    build = steps.find { |step| step['name'] == 'Build & Test (all modules)' }
    assert_includes build.fetch('run'), '--configuration-cache'
  end

  def test_api_and_batch_docker_caches_have_independent_scopes
    %w[api batch].each do |service|
      build = workflow("deploy-#{service}.yaml").fetch('jobs').fetch("build-#{service}")
      step = build.fetch('steps').find { |item| item['uses'] == 'docker/build-push-action@v5' }
      assert_equal "type=gha,scope=#{service}", step.fetch('with').fetch('cache-from')
      assert_equal "type=gha,scope=#{service},mode=max", step.fetch('with').fetch('cache-to')
    end
  end

  def test_docker_gradle_version_matches_the_wrapper
    wrapper = File.read('gradle/wrapper/gradle-wrapper.properties')
    version = wrapper.match(%r{gradle-([0-9.]+)-bin\.zip})[1]
    %w[api batch].each do |service|
      assert_includes File.read("Dockerfile.#{service}"), "FROM gradle:#{version}-jdk21-alpine AS builder"
    end
  end

  def test_api_deploy_has_one_main_route_after_successful_build
    ci = workflow('ci.yml')
    api = workflow('deploy-api.yaml')
    trigger = api[true]

    assert_equal ['tags'], trigger.fetch('push').keys
    assert_equal ['v*.*.*', 'api-v*.*.*', 'release-v*.*.*'], trigger.fetch('push').fetch('tags')
    assert trigger.key?('workflow_call')
    callers = ci.fetch('jobs').select { |_name, job| job['uses'] == './.github/workflows/deploy-api.yaml' }
    assert_equal ['deploy-api'], callers.keys
    caller = callers.fetch('deploy-api')
    assert_equal 'Build & Test', ci.fetch('jobs').fetch('build').fetch('name')
    assert_equal %w[build integration-issue-331], caller.fetch('needs')
    assert_equal "${{ github.event_name == 'push' && github.ref == 'refs/heads/main' }}", caller.fetch('if')
  end

  def test_deployment_routes_successful_main_push_ci_and_preserves_tag_releases
    %w[api batch].each do |service|
      doc = workflow("deploy-#{service}.yaml")
      trigger = doc[true]
      assert trigger.key?('workflow_call'), 'workflow_call trigger is missing'
      caller = workflow('ci.yml')['jobs']["deploy-#{service}"]
      assert_equal %w[build integration-issue-331], caller['needs']
      assert_includes caller['if'], "refs/heads/main"
      assert_includes caller['if'], "push"
      assert_equal "./.github/workflows/deploy-#{service}.yaml", caller['uses']
      assert_includes trigger['push']['tags'], "#{service}-v*.*.*"
      assert doc['concurrency'], "#{service} concurrency missing"
      assert_equal "stockwellness-#{service}-production", doc['concurrency']['group']
      assert_equal false, doc['concurrency']['cancel-in-progress']
      guard = doc['jobs']['verify-ci']['if']
      %w[tag push main].each { |word| assert_includes guard, word }
      assert_includes doc['env']['DEPLOY_SHA'], 'github.sha'
      assert_includes doc['env']['DEPLOY_TAG'], 'github.sha'
      verify = doc['jobs']['verify-ci']['steps'].map { |s| s['run'] }.compact.join("\n")
      assert_includes verify, 'ref/heads/main'
      assert_includes verify, 'DEPLOY_SHA'
      assert_includes verify, 'select(.event != "pull_request")'
      assert_includes verify, 'actions/runs/'
      assert_includes verify, 'Build & Test'
      build = doc['jobs']["build-#{service}"]['steps']
      assert_equal '${{ env.DEPLOY_SHA }}', build.find { |s| s['uses'] == 'actions/checkout@v4' }['with']['ref']
      meta = build.find { |s| s['id'] == 'meta' }['with']['tags']
      assert_includes meta, '${{ env.DEPLOY_TAG }}'
      deploy = doc['jobs']["deploy-#{service}"]['steps'].map { |s| s['run'] }.compact.join("\n")
      assert_includes deploy, '${{ env.DEPLOY_TAG }}'
      assert_includes deploy, '${{ env.DEPLOY_SHA }}'
      assert_includes deploy, 'ref/heads/main'
    end
  end
  def test_verification_script_rejects_stale_sha_and_unsuccessful_or_pr_ci
    sha = 'a' * 40
    good = { workflow_runs: [{ id: 42, head_sha: sha, event: 'push', status: 'in_progress', conclusion: nil }] }
    Dir.mktmpdir do |dir|
      fake = File.join(dir, 'gh')
      File.write(fake, "#!/bin/bash\ncase \"$1\" in api) case \"$2\" in */git/ref/heads/main) echo \"$GH_FIXTURE_MAIN\";; */actions/runs/*/jobs*) printf '%s' \"$GH_FIXTURE_JOBS\";; *) printf '%s' \"$GH_FIXTURE_RUNS\";; esac;; esac\n")
      File.chmod(0o755, fake)
      %w[api batch].each do |service|
        script = workflow("deploy-#{service}.yaml")['jobs']['verify-ci']['steps'][0]['run']
        run = lambda do |event, current, results, job_status = 'success'|
          env = { 'PATH' => "#{dir}:#{ENV.fetch('PATH')}", 'GITHUB_REF' => event == 'workflow_run' ? 'refs/heads/main' : 'refs/tags/v1.0.0',
                  'REPOSITORY' => 'owner/repo', 'DEPLOY_SHA' => sha,
                  'GH_FIXTURE_MAIN' => current, 'GH_FIXTURE_RUNS' => JSON.generate(results),
                  'GH_FIXTURE_JOBS' => JSON.generate({ jobs: [{name: 'Build & Test', status: 'completed', conclusion: job_status}] }) }
          Open3.capture3(env, 'bash', '-eo', 'pipefail', '-c', script)[2].success?
        end
        assert run.call('workflow_run', sha, { workflow_runs: [] }), "#{service} rejects current main SHA"
        refute run.call('workflow_run', 'b' * 40, good), "#{service} allows stale main"
        assert run.call('push', 'b' * 40, good), "#{service} rejects valid tag"
        refute run.call('push', sha, { workflow_runs: [] }), "#{service} accepts absent CI"
        wrong_sha = Marshal.load(Marshal.dump(good))
        wrong_sha[:workflow_runs][0][:head_sha] = 'b' * 40
        refute run.call('push', sha, wrong_sha), "#{service} accepts another commit's CI"
        second_guard = workflow("deploy-#{service}.yaml")['jobs']["deploy-#{service}"]['steps'].find { |step| step['name'] == 'Reject superseded main deployment' }['run']
        guard_env = { 'PATH' => "#{dir}:#{ENV.fetch('PATH')}", 'REPOSITORY' => 'owner/repo', 'DEPLOY_SHA' => sha, 'GH_FIXTURE_MAIN' => 'b' * 40 }
        refute Open3.capture3(guard_env, 'bash', '-eo', 'pipefail', '-c', second_guard)[2].success?, "#{service} allows a stale webhook"
        %w[failure cancelled skipped].each { |status| refute run.call('push', sha, good, status), "#{service} accepts #{status} build" }
        %w[pull_request].each do |bad|
          fixture = Marshal.load(Marshal.dump(good))
          if bad == 'pull_request'
            fixture[:workflow_runs][0][:event] = bad
          else
            fixture[:workflow_runs][0][:conclusion] = bad
          end
          refute run.call('push', sha, fixture), "#{service} accepts #{bad} CI"
        end
      end
    end
  end

end
